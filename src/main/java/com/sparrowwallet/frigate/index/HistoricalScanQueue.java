package com.sparrowwallet.frigate.index;

import java.util.ArrayDeque;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.function.BooleanSupplier;

/**
 * Shares the historical scans that run at once between clients: each client may run a limited number, and waiting clients take turns to
 * start one, so that a client with many scans cannot hold up those of others. Each client's own scans start in the order submitted.
 */
public class HistoricalScanQueue {
    private final Executor executor;
    private final int maxRunning;
    private final int maxRunningPerClient;
    //in the order that clients next take their turn
    private final Map<Object, ClientScans> clients = new LinkedHashMap<>();
    private int running;

    public HistoricalScanQueue(Executor executor, int maxRunning, int maxRunningPerClient) {
        this.executor = executor;
        this.maxRunning = maxRunning;
        this.maxRunningPerClient = maxRunningPerClient;
    }

    /**
     * @param client identifies the client, by equality
     * @param cancelled whether the scan is no longer needed, in which case it is dropped rather than started
     */
    public synchronized void submit(Object client, BooleanSupplier cancelled, Runnable task) {
        ClientScans scans = clients.computeIfAbsent(client, _ -> new ClientScans());
        scans.waiting.add(new Scan(cancelled, task));
        //a client that resubscribes repeatedly cancels its earlier scans, so dropping them here bounds its queue by its subscriptions
        scans.dropCancelled();
        startScans();
    }

    /**
     * Drops the client's cancelled scans, as when one of its sessions has closed, rather than leaving them until its next turn.
     */
    public synchronized void dropCancelled(Object client) {
        ClientScans scans = clients.get(client);
        if(scans != null) {
            scans.dropCancelled();
            if(scans.isIdle()) {
                clients.remove(client);
            }
        }
    }

    synchronized int getWaitingCount() {
        return clients.values().stream().mapToInt(scans -> scans.waiting.size()).sum();
    }

    synchronized int getClientCount() {
        return clients.size();
    }

    private void startScans() {
        while(running < maxRunning && startNext()) {
            //started one
        }
    }

    private boolean startNext() {
        for(Iterator<Map.Entry<Object, ClientScans>> it = clients.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<Object, ClientScans> entry = it.next();
            Object client = entry.getKey();
            ClientScans scans = entry.getValue();
            scans.dropCancelled();

            if(scans.isIdle()) {
                it.remove();
            } else if(!scans.waiting.isEmpty() && scans.running < maxRunningPerClient) {
                Scan scan = scans.waiting.poll();
                //to the back, so every other waiting client has a turn first
                it.remove();
                clients.put(client, scans);
                scans.running++;
                running++;
                executor.execute(() -> run(scans, scan));
                return true;
            }
        }

        return false;
    }

    private void run(ClientScans scans, Scan scan) {
        try {
            scan.task.run();
        } finally {
            synchronized(this) {
                scans.running--;
                running--;
                startScans();
            }
        }
    }

    private record Scan(BooleanSupplier cancelled, Runnable task) {}

    private static class ClientScans {
        private final ArrayDeque<Scan> waiting = new ArrayDeque<>();
        private int running;

        private boolean isIdle() {
            return waiting.isEmpty() && running == 0;
        }

        private void dropCancelled() {
            waiting.removeIf(scan -> scan.cancelled.getAsBoolean());
        }
    }
}
