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
                        escaped.append(String.format("\\u%04x", (int) character));
                    } else {
                        escaped.append(character);
                    }
                }
            }
        }
        return escaped.append('"').toString();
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
