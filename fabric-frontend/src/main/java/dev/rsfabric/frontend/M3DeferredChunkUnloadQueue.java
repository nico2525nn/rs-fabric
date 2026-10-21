package dev.rsfabric.frontend;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.function.LongPredicate;
import java.util.function.Consumer;

/** Retains exact unload callbacks until their guarded chunk can be saved without losing its dirty state. */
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

    public void retryReady(LongPredicate isProtected, Consumer<T> retry) {
        for (Iterator<Entry<T>> iterator = entries.iterator(); iterator.hasNext(); ) {
            Entry<T> entry = iterator.next();
            if (!isProtected.test(entry.chunkPos())) {
                retry.accept(entry.callback());
                iterator.remove();
            }
        }
    }

    public int size() {
        return entries.size();
    }
}
