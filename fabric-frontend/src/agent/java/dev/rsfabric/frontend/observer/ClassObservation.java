package dev.rsfabric.frontend.observer;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.List;

record ClassObservation(
        String internalName,
        String loaderClass,
        String loaderId,
        long byteLength,
        int classFileMajorVersion,
        String sha256,
        boolean probeMarkerPresent,
        List<MixinMergedMethodReader.ObservedMethod> observedMixinMethods) {

    static ClassObservation capture(
            String internalName,
            ClassLoader loader,
            byte[] classFileBytes,
            String probeClass,
            byte[] probeMarker,
            List<MixinMergedMethodReader.ObservedMethod> observedMixinMethods) {
        int majorVersion = classFileBytes.length >= 8
                ? ((classFileBytes[6] & 0xff) << 8) | (classFileBytes[7] & 0xff)
                : -1;
        String loaderClass = loader == null ? "bootstrap" : loader.getClass().getName();
        String loaderId = loader == null
                ? "bootstrap"
                : Integer.toHexString(System.identityHashCode(loader));
        boolean markerPresent = internalName.equals(probeClass)
                && containsBytes(classFileBytes, probeMarker);

        return new ClassObservation(
                internalName,
                loaderClass,
                loaderId,
                classFileBytes.length,
                majorVersion,
                sha256(classFileBytes),
                markerPresent,
                List.copyOf(observedMixinMethods));
    }

    long serializedJsonUtf8ByteLength() {
        long byteLength = 2L
                + jsonFieldPrefixLength("internalName") + jsonStringUtf8ByteLength(internalName)
                + 1L + jsonFieldPrefixLength("loaderClass") + jsonStringUtf8ByteLength(loaderClass)
                + 1L + jsonFieldPrefixLength("loaderId") + jsonStringUtf8ByteLength(loaderId)
                + 1L + jsonFieldPrefixLength("byteLength") + decimalLength(this.byteLength)
                + 1L + jsonFieldPrefixLength("classFileMajorVersion") + decimalLength(classFileMajorVersion)
                + 1L + jsonFieldPrefixLength("sha256") + jsonStringUtf8ByteLength(sha256)
                + 1L + jsonFieldPrefixLength("probeMarkerPresent") + (probeMarkerPresent ? 4 : 5)
                + 1L + jsonFieldPrefixLength("observedMixinMethods") + 2L;
        for (int index = 0; index < observedMixinMethods.size(); index++) {
            byteLength += mixinMethodJsonUtf8ByteLength(observedMixinMethods.get(index));
            if (index > 0) {
                byteLength++;
            }
        }
        return byteLength;
    }

    static long mixinMethodJsonUtf8ByteLength(MixinMergedMethodReader.ObservedMethod method) {
        return 2L
                + jsonFieldPrefixLength("name") + jsonStringUtf8ByteLength(method.name())
                + 1L + jsonFieldPrefixLength("descriptor") + jsonStringUtf8ByteLength(method.descriptor())
                + 1L + jsonFieldPrefixLength("observedMixinClassName")
                + (method.mixinClassName() == null ? 4 : jsonStringUtf8ByteLength(method.mixinClassName()));
    }

    String toJson() {
        return "{"
                + "\"internalName\":" + jsonString(internalName) + ","
                + "\"loaderClass\":" + jsonString(loaderClass) + ","
                + "\"loaderId\":" + jsonString(loaderId) + ","
                + "\"byteLength\":" + byteLength + ","
                + "\"classFileMajorVersion\":" + classFileMajorVersion + ","
                + "\"sha256\":" + jsonString(sha256) + ","
                + "\"probeMarkerPresent\":" + probeMarkerPresent + ","
                + "\"observedMixinMethods\":" + observedMixinMethodsJson()
                + "}";
    }

    private String observedMixinMethodsJson() {
        StringBuilder json = new StringBuilder("[");
        for (int index = 0; index < observedMixinMethods.size(); index++) {
            if (index > 0) {
                json.append(',');
            }
            MixinMergedMethodReader.ObservedMethod method = observedMixinMethods.get(index);
            json.append('{')
                    .append("\"name\":").append(jsonString(method.name())).append(',')
                    .append("\"descriptor\":").append(jsonString(method.descriptor())).append(',')
                    .append("\"observedMixinClassName\":")
                    .append(method.mixinClassName() == null ? "null" : jsonString(method.mixinClassName()))
                    .append('}');
        }
        return json.append(']').toString();
    }

    static String jsonString(String value) {
        StringBuilder escaped = new StringBuilder(value.length() + 2).append('"');
        for (int index = 0; index < value.length(); index++) {
            char character = value.charAt(index);
            switch (character) {
                case '"' -> escaped.append("\\\"");
                case '\\' -> escaped.append("\\\\");
                case '\b' -> escaped.append("\\b");
                case '\f' -> escaped.append("\\f");
                case '\n' -> escaped.append("\\n");
                case '\r' -> escaped.append("\\r");
                case '\t' -> escaped.append("\\t");
                default -> {
                    if (character < 0x20) {
                        escaped.append("\\u00");
                        escaped.append(Character.forDigit((character >>> 4) & 0x0f, 16));
                        escaped.append(Character.forDigit(character & 0x0f, 16));
                    } else {
                        escaped.append(character);
                    }
                }
            }
        }
        return escaped.append('"').toString();
    }

    static long jsonStringUtf8ByteLength(String value) {
        return jsonStringUtf8ByteLengthAtMost(value, Long.MAX_VALUE);
    }

    static long jsonStringUtf8ByteLengthAtMost(String value, long maximumBytes) {
        long byteLength = 2;
        for (int index = 0; index < value.length(); index++) {
            char character = value.charAt(index);
            if (character == '"' || character == '\\'
                    || character == '\b' || character == '\f'
                    || character == '\n' || character == '\r' || character == '\t') {
                byteLength += 2;
            } else if (character < 0x20) {
                byteLength += 6;
            } else if (Character.isHighSurrogate(character)) {
                if (index + 1 < value.length() && Character.isLowSurrogate(value.charAt(index + 1))) {
                    byteLength += 4;
                    index++;
                } else {
                    // String.getBytes(UTF_8) replaces an unpaired surrogate with '?' (one byte).
                    byteLength++;
                }
            } else if (Character.isLowSurrogate(character)) {
                byteLength++;
            } else if (character <= 0x7f) {
                byteLength++;
            } else if (character <= 0x7ff) {
                byteLength += 2;
            } else {
                byteLength += 3;
            }
            if (byteLength > maximumBytes) {
                return maximumBytes == Long.MAX_VALUE ? byteLength : maximumBytes + 1;
            }
        }
        return byteLength;
    }

    private static long jsonFieldPrefixLength(String key) {
        return key.length() + 3L; // quoted key and colon
    }

    private static int decimalLength(long value) {
        return Long.toString(value).length();
    }

    private static boolean containsBytes(byte[] haystack, byte[] needle) {
        if (needle.length == 0) {
            return true;
        }
        outer:
        for (int start = 0; start <= haystack.length - needle.length; start++) {
            for (int offset = 0; offset < needle.length; offset++) {
                if (haystack[start + offset] != needle[offset]) {
                    continue outer;
                }
            }
            return true;
        }
        return false;
    }

    private static String sha256(byte[] bytes) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            StringBuilder hexadecimal = new StringBuilder(digest.length * 2);
            for (byte value : digest) {
                hexadecimal.append(Character.forDigit((value >>> 4) & 0x0f, 16));
                hexadecimal.append(Character.forDigit(value & 0x0f, 16));
            }
            return hexadecimal.toString();
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is required by the Java runtime", impossible);
        }
    }

    static byte[] utf8(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }
}
