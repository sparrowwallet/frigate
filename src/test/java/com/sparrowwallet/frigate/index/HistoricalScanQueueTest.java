package com.sparrowwallet.frigate.index;

import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

public class HistoricalScanQueueTest {
    private final ArrayDeque<Runnable> started = new ArrayDeque<>();
    private final List<String> finished = new ArrayList<>();

    private HistoricalScanQueue queue(int maxRunning, int maxRunningPerClient) {
        return new HistoricalScanQueue(started::add, maxRunning, maxRunningPerClient);
    }

    private void submit(HistoricalScanQueue queue, String client, String... scans) {
        for(String scan : scans) {
            queue.submit(client, () -> false, () -> finished.add(scan));
        }
    }

    private void finishAll() {
        while(!started.isEmpty()) {
            started.poll().run();
        }
    }

    @Test
    public void clientIsLimitedWhenOthersAreIdle() {
        HistoricalScanQueue queue = queue(10, 2);
        submit(queue, "a", "a1", "a2", "a3", "a4");
        assertEquals(2, started.size());

        started.poll().run();
        assertEquals(2, started.size());
        finishAll();
        assertEquals(List.of("a1", "a2", "a3", "a4"), finished);
    }

    @Test
    public void waitingClientsTakeTurns() {
        HistoricalScanQueue queue = queue(1, 1);
        submit(queue, "a", "a1", "a2", "a3");
        submit(queue, "b", "b1", "b2");
        submit(queue, "c", "c1");
        assertEquals(1, started.size());

        //new clients join behind those already waiting, and then each takes its turn
        finishAll();
        assertEquals(List.of("a1", "a2", "b1", "c1", "a3", "b2"), finished);
    }

    @Test
    public void busyClientLeavesWorkersForOthers() {
        HistoricalScanQueue queue = queue(4, 2);
        for(int i = 0; i < 100; i++) {
            submit(queue, "a", "a" + i);
        }
        submit(queue, "b", "b1");
        assertEquals(3, started.size());
    }

    @Test
    public void runningScansAreLimited() {
        HistoricalScanQueue queue = queue(3, 2);
        submit(queue, "a", "a1", "a2");
        submit(queue, "b", "b1", "b2");
        assertEquals(3, started.size());
        assertEquals(1, queue.getWaitingCount());
    }

    @Test
    public void cancelledScansAreDroppedWithoutStarting() {
        HistoricalScanQueue queue = queue(1, 1);
        AtomicBoolean cancelled = new AtomicBoolean();
        submit(queue, "a", "a1");
        queue.submit("a", cancelled::get, () -> finished.add("a2"));
        queue.submit("b", cancelled::get, () -> finished.add("b1"));
        submit(queue, "c", "c1");
        cancelled.set(true);

        //dropped when the client submits again
        submit(queue, "a", "a3");
        assertEquals(3, queue.getWaitingCount());
        finishAll();
        assertEquals(List.of("a1", "a3", "c1"), finished);
    }

    @Test
    public void cancelledScansOfClosedSessionAreDroppedWhileBusy() {
        HistoricalScanQueue queue = queue(1, 1);
        AtomicBoolean closed = new AtomicBoolean();
        submit(queue, "a", "a1");
        queue.submit("b", closed::get, () -> finished.add("b1"));
        //another session of the same client
        submit(queue, "b", "b2");
        queue.submit("c", closed::get, () -> finished.add("c1"));
        closed.set(true);

        queue.dropCancelled("b");
        queue.dropCancelled("c");
        assertEquals(1, queue.getWaitingCount());
        assertEquals(2, queue.getClientCount());
        //a scan that is already cancelled does not wait at all
        queue.submit("a", closed::get, () -> finished.add("a2"));
        assertEquals(1, queue.getWaitingCount());
        finishAll();
        assertEquals(List.of("a1", "b2"), finished);
    }

    @Test
    public void failedScanFreesItsPlace() {
        HistoricalScanQueue queue = queue(1, 1);
        queue.submit("a", () -> false, () -> {
            throw new OutOfMemoryError("test");
        });
        submit(queue, "a", "a1");

        assertThrows(OutOfMemoryError.class, () -> started.poll().run());
        finishAll();
        assertEquals(List.of("a1"), finished);
    }

    @Test
    public void finishedClientsAreForgotten() {
        HistoricalScanQueue queue = queue(2, 1);
        for(int i = 0; i < 5; i++) {
            submit(queue, "client" + i, "scan" + i);
        }
        finishAll();

        assertEquals(5, finished.size());
        assertEquals(0, queue.getClientCount());
    }
}
