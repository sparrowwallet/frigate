package com.sparrowwallet.frigate.electrum;

import com.sparrowwallet.drongo.protocol.Sha256Hash;
import com.sparrowwallet.drongo.silentpayments.SilentPaymentScanAddress;

import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

public class SilentPaymentAddressSubscription {
    private final SilentPaymentScanAddress address;
    private final Set<Integer> labels;
    private final int startHeight;
    private final AtomicInteger highestBlockHeight = new AtomicInteger();
    private final Set<Sha256Hash> mempoolTxids = ConcurrentHashMap.newKeySet();
    private volatile boolean active;
    private volatile boolean historicalComplete;
    //live updates held until the historical scan completes
    private Integer heldFromBlockHeight;
    private Set<Sha256Hash> heldMempoolTxids;
    private final AtomicBoolean pendingHistoricalRescan = new AtomicBoolean(false);
    private final AtomicLong scanEpoch = new AtomicLong();

    public SilentPaymentAddressSubscription(SilentPaymentScanAddress address, Set<Integer> labels, int startHeight) {
        this.address = address;
        this.labels = labels;
        this.startHeight = startHeight;
    }

    public int getStartHeight() {
        return startHeight;
    }

    public boolean isActive() {
        return active;
    }

    public void setActive(boolean active) {
        this.active = active;
    }

    public BooleanSupplier captureScanCancellation() {
        long captured = scanEpoch.get();
        return () -> scanEpoch.get() != captured;
    }

    //synchronized so that once this returns, a scan it cancels can no longer change the held updates or complete the subscription
    public synchronized void invalidateInFlightScans() {
        scanEpoch.incrementAndGet();
    }

    public boolean isHistoricalComplete() {
        return historicalComplete;
    }

    /**
     * Discards the held updates that a historical scan about to start will cover: all of them, except for new blocks if it ends at a height.
     */
    public synchronized void beginHistoricalScan(Integer endHeight, BooleanSupplier cancelled) {
        if(!cancelled.getAsBoolean()) {
            if(endHeight == null) {
                heldFromBlockHeight = null;
            }
            heldMempoolTxids = null;
        }
    }

    /**
     * Starts holding mempool updates. Those before this are covered by the scan of the whole mempool that is about to start.
     */
    public synchronized void beginHistoricalMempoolScan(BooleanSupplier cancelled) {
        if(!cancelled.getAsBoolean()) {
            heldMempoolTxids = new HashSet<>();
        }
    }

    /**
     * Holds an update for new blocks if the historical scan has not completed.
     * @return true if held, or false if the blocks should be scanned now
     */
    public synchronized boolean holdBlocksUpdate(int fromBlockHeight) {
        if(historicalComplete) {
            return false;
        }

        heldFromBlockHeight = heldFromBlockHeight == null ? fromBlockHeight : Math.min(heldFromBlockHeight, fromBlockHeight);
        return true;
    }

    /**
     * Holds an update for new mempool transactions if the historical scan has not completed.
     * @return true if held, or false if the transactions should be scanned now
     */
    public synchronized boolean holdMempoolUpdate(Set<Sha256Hash> txids) {
        if(historicalComplete) {
            return false;
        }

        if(heldMempoolTxids != null) {
            heldMempoolTxids.addAll(txids);
        }
        return true;
    }

    /**
     * Takes the held updates, or marks the historical scan as complete if there are none.
     * @return the held updates to scan, or null if the historical scan is complete or was cancelled
     */
    public synchronized HeldUpdates takeHeldUpdatesOrComplete(BooleanSupplier cancelled) {
        if(cancelled.getAsBoolean()) {
            return null;
        }

        Integer fromBlockHeight = heldFromBlockHeight;
        Set<Sha256Hash> txids = heldMempoolTxids == null ? Set.of() : heldMempoolTxids;
        heldFromBlockHeight = null;
        if(fromBlockHeight == null && txids.isEmpty()) {
            historicalComplete = true;
            heldMempoolTxids = null;
            return null;
        }

        heldMempoolTxids = new HashSet<>();
        return new HeldUpdates(fromBlockHeight, txids);
    }

    /**
     * @param fromBlockHeight the lowest height of the new blocks, or null if there are none
     * @param mempoolTxids the new mempool transactions
     */
    public record HeldUpdates(Integer fromBlockHeight, Set<Sha256Hash> mempoolTxids) {}

    public void markPendingHistoricalRescan() {
        pendingHistoricalRescan.set(true);
    }

    public boolean isPendingHistoricalRescan() {
        return pendingHistoricalRescan.get();
    }

    public boolean consumePendingHistoricalRescan() {
        return pendingHistoricalRescan.getAndSet(false);
    }

    public SilentPaymentScanAddress getAddress() {
        return address;
    }

    public Set<Integer> getLabels() {
        return labels;
    }

    public int getHighestBlockHeight() {
        return highestBlockHeight.get();
    }

    public void accumulateMaxBlockHeight(int candidate) {
        highestBlockHeight.accumulateAndGet(candidate, Math::max);
    }

    public void accumulateMinBlockHeight(int candidate) {
        highestBlockHeight.accumulateAndGet(candidate, Math::min);
    }

    public Set<Sha256Hash> getMempoolTxids() {
        return mempoolTxids;
    }
}
