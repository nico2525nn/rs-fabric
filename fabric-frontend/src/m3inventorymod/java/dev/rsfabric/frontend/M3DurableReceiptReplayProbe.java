package dev.rsfabric.frontend;

import net.minecraft.server.MinecraftServer;

/** Resubmits the exact saved receipt on the first normal server tick after an inventory commit. */
public final class M3DurableReceiptReplayProbe {
    private boolean replayed;

    public void afterCommit(MinecraftServer server) {
        if (replayed) {
            return;
        }
        M3WorldCommitPersistentState.Snapshot snapshot =
                M3WorldCommitPersistentState.committedSnapshotForTest(server);
        if (snapshot == null || snapshot.playerInventoryTransition() == null) {
            return;
        }
        if (snapshot.revision() != 1 || M3WorldCommitPersistentState.shouldDeferM3TickForDurableCommitIo(server)) {
            throw new IllegalStateException("M3 receipt replay probe expected the completed first inventory commit");
        }
        String encoded = snapshot.toRustWorldCommitReceipt().encode();
        Object acknowledgment;
        try {
            Class<?> bridge = Class.forName("dev.rsfabric.bridge.Phase4NativeEventBridge", true,
                    ClassLoader.getSystemClassLoader());
            acknowledgment = bridge.getMethod("recordM3WorldDurableReceipt", Object.class, String.class)
                    .invoke(null, server, encoded);
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("M3 receipt replay probe could not call the Java bridge", error);
        }
        if (!("RSFM3ACK|1|replayed|" + encoded).equals(acknowledgment)) {
            throw new IllegalStateException("M3 receipt replay probe did not receive the original receipt");
        }
        replayed = true;
        System.out.printf("RS_FABRIC_M3_TEST_DURABLE_RECEIPT_REPLAYED sequence=%d revision=%d "
                        + "original_receipt=true server_thread=true%n",
                snapshot.sequence(), snapshot.revision());
    }
}
