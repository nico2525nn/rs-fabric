package dev.rsfabric.frontend;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.function.BiPredicate;
import java.util.function.LongPredicate;

/** Retains exact unload callbacks until persistence succeeds and the callback completes. */
public final class M3DeferredChunkUnloadQueue<T> {
    private record Entry<T>(long chunkPos, T callback) {}

    private final Deque<Entry<T>> entries = new ArrayDeque<>();
    private boolean retrying;

    public boolean deferIfProtected(long chunkPos, T callback, LongPredicate isProtected) {
        if (!isProtected.test(chunkPos)) {
            return false;
        }
        entries.add(new Entry<>(chunkPos, callback));
        return true;
    }

    /** Removes an entry only when retry returns true; false and thrown failures retain the callback. */
    public void retryReady(LongPredicate isProtected, BiPredicate<Long, T> retry) {
        if (retrying) {
            return;
        }

        int attempts = entries.size();
        Deque<Entry<T>> retained = new ArrayDeque<>(attempts);
        retrying = true;
        try {
            for (int i = 0; i < attempts; i++) {
                Entry<T> entry = entries.removeFirst();
                try {
                    if (isProtected.test(entry.chunkPos())
                            || !retry.test(entry.chunkPos(), entry.callback())) {
                        retained.addLast(entry);
                    }
                } catch (RuntimeException | Error failure) {
                    retained.addLast(entry);
                    throw failure;
                }
            }
        } catch (RuntimeException | Error failure) {
            prepend(retained);
            throw failure;
        } finally {
            retrying = false;
        }

        prepend(retained);
    }

    private void prepend(Deque<Entry<T>> retained) {
        while (!retained.isEmpty()) {
            entries.addFirst(retained.removeLast());
        }
    }

    public int size() {
        return entries.size();
    }
}
