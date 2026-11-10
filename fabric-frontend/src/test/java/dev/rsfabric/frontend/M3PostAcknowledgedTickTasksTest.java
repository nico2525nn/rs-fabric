package dev.rsfabric.frontend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

final class M3PostAcknowledgedTickTasksTest {
    @Test
    void drainsInFifoOrderWithoutRunningOrDrainingAnotherServersTasks() {
        Object firstServer = new Object();
        Object secondServer = new Object();
        List<String> ran = new ArrayList<>();

        M3PostAcknowledgedTickTasks.enqueue(firstServer, () -> ran.add("first"));
        M3PostAcknowledgedTickTasks.enqueue(firstServer, () -> ran.add("second"));
        M3PostAcknowledgedTickTasks.enqueue(secondServer, () -> ran.add("other-server"));

        List<Runnable> firstServerTasks = M3PostAcknowledgedTickTasks.take(firstServer);
        assertEquals(List.of(), ran);
        assertEquals(2, firstServerTasks.size());
        assertEquals(List.of(), M3PostAcknowledgedTickTasks.take(firstServer));

        firstServerTasks.forEach(Runnable::run);
        assertEquals(List.of("first", "second"), ran);

        M3PostAcknowledgedTickTasks.take(secondServer).forEach(Runnable::run);
        assertEquals(List.of("first", "second", "other-server"), ran);
    }

    @Test
    void clearDiscardsOnlyTheStoppedServersTasks() {
        Object stoppedServer = new Object();
        Object liveServer = new Object();

        M3PostAcknowledgedTickTasks.enqueue(stoppedServer, () -> {});
        M3PostAcknowledgedTickTasks.enqueue(liveServer, () -> {});
        M3PostAcknowledgedTickTasks.clear(stoppedServer);

        assertEquals(List.of(), M3PostAcknowledgedTickTasks.take(stoppedServer));
        assertEquals(1, M3PostAcknowledgedTickTasks.take(liveServer).size());
    }

    @Test
    void rejectsMissingServerOrContinuation() {
        assertThrows(IllegalArgumentException.class, () -> M3PostAcknowledgedTickTasks.enqueue(null, () -> {}));
        assertThrows(IllegalArgumentException.class, () -> M3PostAcknowledgedTickTasks.enqueue(new Object(), null));
    }
}
