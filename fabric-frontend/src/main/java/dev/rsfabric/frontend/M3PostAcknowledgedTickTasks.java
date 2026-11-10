package dev.rsfabric.frontend;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;

/** Retains exact server-thread fixture continuations until the Rust-coordinated tick is acknowledged. */
final class M3PostAcknowledgedTickTasks {
    private static final Map<Object, List<Runnable>> TASKS = Collections.synchronizedMap(new WeakHashMap<>());

    private M3PostAcknowledgedTickTasks() {}

    static void enqueue(Object server, Runnable task) {
        if (server == null || task == null) {
            throw new IllegalArgumentException("M3 post-ACK task requires its exact server and continuation");
        }
        synchronized (TASKS) {
            TASKS.computeIfAbsent(server, ignored -> new ArrayList<>()).add(task);
        }
    }

    static List<Runnable> take(Object server) {
        if (server == null) {
            return List.of();
        }
        synchronized (TASKS) {
            List<Runnable> tasks = TASKS.remove(server);
            return tasks == null ? List.of() : List.copyOf(tasks);
        }
    }

    static void clear(Object server) {
        if (server == null) {
            return;
        }
        synchronized (TASKS) {
            TASKS.remove(server);
        }
    }
}
