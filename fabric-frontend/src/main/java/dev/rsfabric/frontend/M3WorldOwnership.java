package dev.rsfabric.frontend;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Bounded per-tick owner assignments for the exact loaded worlds seen by the Java server thread. */
final class M3WorldOwnership {
    static final String SNAPSHOT_PROTOCOL_VERSION = "1";
    static final int MAX_LOADED_WORLDS = 256;
    static final int MAX_DIMENSION_ID_BYTES = 256;
    static final int MAX_SNAPSHOT_BYTES = 64 * 1024;
    static final int MAX_PERMIT_FIELDS = 10 + (3 * MAX_LOADED_WORLDS);
    static final int KNOWN_DOMAIN_MASK = (1 << M3WorldTickDomainTrace.Domain.values().length) - 1;

    record Assignment(String dimensionId, int rustOwnedMask, int javaOwnedMask) {
        Assignment {
            requireDimensionId(dimensionId);
            if ((rustOwnedMask & javaOwnedMask) != 0
                    || (rustOwnedMask | javaOwnedMask) != KNOWN_DOMAIN_MASK) {
                throw new IllegalArgumentException("M3 world owner map must assign every domain once");
            }
        }

        boolean javaOwns(M3WorldTickDomainTrace.Domain domain) {
            return domain != null && (javaOwnedMask & (1 << domain.ordinal())) != 0;
        }

        boolean rustOwns(M3WorldTickDomainTrace.Domain domain) {
            return domain != null && (rustOwnedMask & (1 << domain.ordinal())) != 0;
        }

        boolean owns(M3WorldTickDomainTrace.Domain domain) {
            return javaOwns(domain) || rustOwns(domain);
        }
    }

    private final List<Assignment> assignments;
    private final Map<String, Assignment> assignmentsByDimension;

    private M3WorldOwnership(List<Assignment> assignments) {
        if (assignments == null || assignments.isEmpty() || assignments.size() > MAX_LOADED_WORLDS) {
            throw new IllegalArgumentException("M3 world owner map has an invalid dimension count");
        }
        Set<String> dimensions = new HashSet<>();
        Map<String, Assignment> assignmentsByDimension = new HashMap<>();
        for (Assignment assignment : assignments) {
            if (assignment == null || !dimensions.add(assignment.dimensionId())) {
                throw new IllegalArgumentException("M3 world owner map has a duplicate or missing dimension");
            }
            assignmentsByDimension.put(assignment.dimensionId(), assignment);
        }
        this.assignments = List.copyOf(assignments);
        this.assignmentsByDimension = Map.copyOf(assignmentsByDimension);
    }

    static M3WorldOwnership javaOwned(List<String> dimensionIds) {
        validateDimensions(dimensionIds);
        List<Assignment> assignments = new ArrayList<>(dimensionIds.size());
        for (String dimensionId : dimensionIds) {
            assignments.add(new Assignment(dimensionId, 0, KNOWN_DOMAIN_MASK));
        }
        return new M3WorldOwnership(assignments);
    }

    static String encodeLoadedWorldSnapshot(List<String> dimensionIds) {
        validateDimensions(dimensionIds);
        StringBuilder encoded = new StringBuilder("RSFW|").append(SNAPSHOT_PROTOCOL_VERSION)
                .append('|').append(dimensionIds.size());
        for (String dimensionId : dimensionIds) {
            encoded.append('|').append(dimensionId);
        }
        String snapshot = encoded.toString();
        if (snapshot.length() > MAX_SNAPSHOT_BYTES) {
            throw new IllegalArgumentException("M3 loaded-world snapshot exceeds its byte bound");
        }
        return snapshot;
    }

    static M3WorldOwnership decodePermitFields(String[] fields, int firstField, int count) {
        if (fields == null || count <= 0 || count > MAX_LOADED_WORLDS || firstField < 0
                || fields.length != firstField + (3 * count)) {
            throw new IllegalArgumentException("M3 tick permit has an invalid world owner map length");
        }
        List<Assignment> assignments = new ArrayList<>(count);
        boolean nativeTimeAssigned = false;
        for (int index = 0; index < count; index++) {
            int field = firstField + index * 3;
            Assignment assignment = new Assignment(
                    fields[field],
                    parseCanonicalMask(fields[field + 1], "Rust owner mask"),
                    parseCanonicalMask(fields[field + 2], "Java owner mask"));
            int nativeTimeMask = 1 << M3WorldTickDomainTrace.Domain.TIME.ordinal();
            if ((assignment.rustOwnedMask() != 0 && assignment.rustOwnedMask() != nativeTimeMask)
                    || assignment.javaOwnedMask() != (KNOWN_DOMAIN_MASK ^ assignment.rustOwnedMask())) {
                throw new IllegalArgumentException(
                        "M3 Java-world permit contains an unsupported native world domain assignment");
            }
            if (assignment.rustOwnedMask() != 0) {
                if (nativeTimeAssigned || !"minecraft:overworld".equals(assignment.dimensionId())) {
                    throw new IllegalArgumentException(
                            "M3 Rust time ownership is limited to one exact Overworld assignment");
                }
                nativeTimeAssigned = true;
            }
            assignments.add(assignment);
        }
        return new M3WorldOwnership(assignments);
    }

    void requireExactDimensions(List<String> dimensionIds) {
        validateDimensions(dimensionIds);
        if (dimensionIds.size() != assignments.size()) {
            throw new IllegalArgumentException("M3 tick permit loaded-world count changed before dispatch");
        }
        for (int index = 0; index < dimensionIds.size(); index++) {
            if (!assignments.get(index).dimensionId().equals(dimensionIds.get(index))) {
                throw new IllegalArgumentException("M3 tick permit loaded-world order or identity changed");
            }
        }
    }

    Assignment assignmentFor(String dimensionId) {
        return assignmentsByDimension.get(dimensionId);
    }

    List<Assignment> assignments() {
        return assignments;
    }

    List<String> dimensions() {
        return assignments.stream().map(Assignment::dimensionId).toList();
    }

    void requireJavaOwnedDomains() {
        if (assignments.stream().anyMatch(assignment -> assignment.rustOwnedMask() != 0)) {
            throw new IllegalArgumentException("M3 tick permit assigns Rust domains without Rust-time admission");
        }
    }

    void requireRustOverworldTimeDomain() {
        Assignment overworld = assignmentFor("minecraft:overworld");
        long rustOwnedAssignments = assignments.stream()
                .filter(assignment -> assignment.rustOwnedMask() != 0)
                .count();
        if (overworld == null
                || !overworld.rustOwns(M3WorldTickDomainTrace.Domain.TIME)
                || rustOwnedAssignments != 1) {
            throw new IllegalArgumentException(
                    "M3 Rust-time admission requires exactly one Rust-owned Overworld time domain");
        }
    }

    private static int parseCanonicalMask(String value, String field) {
        try {
            int parsed = Integer.parseUnsignedInt(value);
            if (!Integer.toUnsignedString(parsed).equals(value) || (parsed & ~KNOWN_DOMAIN_MASK) != 0) {
                throw new NumberFormatException("mask is not canonical or contains unknown domain bits");
            }
            return parsed;
        } catch (NumberFormatException error) {
            throw new IllegalArgumentException("M3 tick permit has an invalid " + field, error);
        }
    }

    private static void validateDimensions(List<String> dimensionIds) {
        if (dimensionIds == null || dimensionIds.isEmpty() || dimensionIds.size() > MAX_LOADED_WORLDS) {
            throw new IllegalArgumentException("M3 loaded-world set has an invalid dimension count");
        }
        Set<String> dimensions = new HashSet<>();
        for (String dimensionId : dimensionIds) {
            requireDimensionId(dimensionId);
            if (!dimensions.add(dimensionId)) {
                throw new IllegalArgumentException("M3 loaded-world set contains a duplicate dimension");
            }
        }
    }

    static void requireDimensionId(String dimensionId) {
        if (dimensionId == null
                || dimensionId.length() > MAX_DIMENSION_ID_BYTES
                || !validResourceId(dimensionId)) {
            throw new IllegalArgumentException("M3 loaded-world set has a non-canonical dimension identifier");
        }
    }

    private static boolean validResourceId(String value) {
        int separator = value.indexOf(':');
        if (separator <= 0 || separator != value.lastIndexOf(':') || separator == value.length() - 1) {
            return false;
        }
        for (int index = 0; index < value.length(); index++) {
            char current = value.charAt(index);
            if (index < separator) {
                if (!(current >= 'a' && current <= 'z')
                        && !(current >= '0' && current <= '9')
                        && current != '_' && current != '.' && current != '-') {
                    return false;
                }
            } else if (index > separator
                    && !(current >= 'a' && current <= 'z')
                    && !(current >= '0' && current <= '9')
                    && current != '_' && current != '.' && current != '/' && current != '-') {
                return false;
            }
        }
        return true;
    }
}
