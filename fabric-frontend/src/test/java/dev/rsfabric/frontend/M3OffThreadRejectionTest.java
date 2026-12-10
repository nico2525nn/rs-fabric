package dev.rsfabric.frontend;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.rsfabric.bridge.Phase4NativeEventBridge;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class M3OffThreadRejectionTest {
    @TempDir
    Path directory;

    @Test
    void aRefusalOffTheThreadOfAStoppedServerLogsExactlyOneLine() throws Exception {
        M3OffThreadTestServer server = M3OffThreadTestServer.allocate(directory, true);
        PrintStream originalErr = System.err;
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        System.setErr(new PrintStream(captured, true, StandardCharsets.UTF_8));
        try {
            M3PlayerSessionBridge.rejectPlayerActionWriteIntent(server, "during-shutdown");
        } finally {
            System.setErr(originalErr);
            Phase4NativeEventBridge.consumeM3RefusedStopFailure(server);
        }
        List<String> marked = captured.toString(StandardCharsets.UTF_8).lines()
                .filter(line -> line.startsWith("RS_FABRIC_M3_REFUSED_ON_STOPPED_SERVER"))
                .toList();
        assertEquals(List.of("RS_FABRIC_M3_REFUSED_ON_STOPPED_SERVER reason=during-shutdown"), marked);
    }

    @Test
    void aRefusalOffTheThreadOfAStoppedServerIsRecordedAndDoesNotRecurse() throws Exception {
        M3OffThreadTestServer server = M3OffThreadTestServer.allocate(directory, true);
        try {
            // Before the fix, execute() ran the hop inline, the hop re-entered the off-thread branch, and the
            // chain ended in StackOverflowError. The refusal must return normally and record itself.
            assertDoesNotThrow(() -> M3PlayerSessionBridge.rejectPlayerActionWriteIntent(
                    server, "stopped-server-off-thread-refusal"));
            assertEquals(0, server.executeCalls, "a stopped server must not be hopped to");
            assertTrue(Phase4NativeEventBridge.m3RefusedStopFailurePending());
        } finally {
            Phase4NativeEventBridge.consumeM3RefusedStopFailure(server);
        }
    }

    @Test
    void aRefusalIsRecordedBeforeTheHopAndQueuedRejectionsCoalesce() throws Exception {
        M3OffThreadTestServer server = M3OffThreadTestServer.allocate(directory, false);
        try {
            M3PlayerSessionBridge.rejectPlayerActionWriteIntent(server, "first-off-thread-refusal");
            M3PlayerSessionBridge.rejectPlayerActionWriteIntent(server, "second-off-thread-refusal");
            assertEquals(1, server.executeCalls, "one queued rejection is enough");
            assertTrue(server.refusalRecordedBeforeHop, "the refusal must be recorded before the hop");
            assertEquals(1, server.queued.size());

            // Drain the queued hop on the server thread: it must stop the server once, not loop.
            server.fakeOnThread = true;
            assertDoesNotThrow(() -> server.queued.get(0).run());
            assertEquals(1, server.stopCalls);
        } finally {
            Phase4NativeEventBridge.consumeM3RefusedStopFailure(server);
        }
    }

    @Test
    void aStoppedServerRefusalLeavesNoQueuedHopBehind() throws Exception {
        M3OffThreadTestServer server = M3OffThreadTestServer.allocate(directory, true);
        try {
            M3PlayerSessionBridge.rejectPlayerActionWriteIntent(server, "during-shutdown");
            assertTrue(server.queued.isEmpty());
            assertTrue(Phase4NativeEventBridge.m3RefusedStopFailurePending());
            // The stop completion of this server carries exactly the recorded refusal, once.
            assertEquals(
                    "M3 world write refused after a fail-closed stop: during-shutdown",
                    Phase4NativeEventBridge.consumeM3RefusedStopFailure(server));
            assertNull(Phase4NativeEventBridge.consumeM3RefusedStopFailure(server));
            assertFalse(Phase4NativeEventBridge.m3RefusedStopFailurePending());
        } finally {
            Phase4NativeEventBridge.consumeM3RefusedStopFailure(server);
        }
    }
}
