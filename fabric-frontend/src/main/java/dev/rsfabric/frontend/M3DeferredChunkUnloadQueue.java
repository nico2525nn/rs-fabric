package dev.rsfabric.frontend;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.function.BiPredicate;
import java.util.function.LongPredicate;

/** Retains exact unload callbacks until persistence succeeds and the callback completes. */
public final class M3DeferredChunkUnloadQueue<T> {
    private record Entry<T>(long chunkPos, T callback) {}

    private final List<Entry<T>> entries = new ArrayList<>();

    public boolean deferIfProtected(long chunkPos, T callback, LongPredicate isProtected) {
        if (!isProtected.test(chunkPos)) {
            return false;
        }
        entries.add(new Entry<>(chunkPos, callback));
        return true;
    }

    /** Removes an entry only when retry returns true; false and thrown failures retain the callback. */
    public void retryReady(LongPredicate isProtected, BiPredicate<Long, T> retry) {
        for (Iterator<Entry<T>> iterator = entries.iterator(); iterator.hasNext(); ) {
            Entry<T> entry = iterator.next();
            if (!isProtected.test(entry.chunkPos())) {
                if (retry.test(entry.chunkPos(), entry.callback())) {
                    iterator.remove();
                }
            }
        }
    }

    public int size() {
        return entries.size();
    }
}
