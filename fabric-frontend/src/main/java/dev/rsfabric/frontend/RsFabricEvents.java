package dev.rsfabric.frontend;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * Appends evidence events as JSON lines to {@code RS_FABRIC_EVENTS} (docs/goal/SIMPLIFY_EVENTS.md). The schema is
 * the dataclass union in scripts/rs_events.py; scripts/test_rs_events.py checks every {@code emit} call site.
 */
final class RsFabricEvents {
    private RsFabricEvents() {}

    /** Writes one line in one {@code write}; a failure goes to stderr, which every verifier rejects. */
    static void emit(String kind, Map<String, ?> fields) {
        String path = System.getenv("RS_FABRIC_EVENTS");
        if (path == null) {
            return;
        }
        JsonObject line = new Gson().toJsonTree(fields).getAsJsonObject();
        line.addProperty("event", kind);
        try (FileOutputStream out = new FileOutputStream(path, true)) {
            out.write((line + "\n").getBytes(StandardCharsets.UTF_8));
        } catch (IOException error) {
            System.err.println("rs-fabric event stream write failed: " + error);
        }
    }
}
