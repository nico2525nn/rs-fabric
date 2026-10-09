package dev.rsfabric.bridge;

import java.io.IOException;
import java.io.InputStream;
import java.util.Objects;

/** Holds the embedded Minecraft console reader away from the host process stdin. */
final class EmbeddedConsoleInputStream extends InputStream {
    private boolean closed;

    @Override
    public synchronized int read() throws IOException {
        awaitClose();
        return -1;
    }

    @Override
    public synchronized int read(byte[] bytes, int offset, int length) throws IOException {
        Objects.checkFromIndexSize(offset, length, bytes.length);
        if (length == 0) {
            return 0;
        }
        awaitClose();
        return -1;
    }

    @Override
    public synchronized void close() {
        closed = true;
        notifyAll();
    }

    private void awaitClose() throws IOException {
        while (!closed) {
            try {
                wait();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException("embedded console input was interrupted", interrupted);
            }
        }
    }
}
