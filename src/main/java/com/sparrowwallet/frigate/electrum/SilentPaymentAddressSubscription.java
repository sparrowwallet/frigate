package com.sparrowwallet.frigate.electrum;

import com.sparrowwallet.drongo.protocol.Sha256Hash;
import com.sparrowwallet.drongo.silentpayments.SilentPaymentScanAddress;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;

public class SilentPaymentAddressSubscription {
    private static final long NOT_REQUESTED = -1;

    private final SilentPaymentScanAddress address;
    private final Set<Integer> labels;
    private final int startHeight;
    private final AtomicInteger highestBlockHeight = new AtomicInteger();
    private final Set<Sha256Hash> mempoolTxids = ConcurrentHashMap.newKeySet();
    private volatile boolean active;
    private volatile boolean historicalComplete;
    //live updates not yet scanned: the lowest height of new blocks, and the new mempool transactions of each update, in the sets shared between subscriptions
    //these are null if there are no new blocks, and if a historical scan of the whole mempool is still to come
    private Integer pendingFromBlockHeight;
    private List<Set<Sha256Hash>> pendingMempoolTxids;
    //the scan epochs in which live scans were last requested that have not yet taken these updates
    private long blocksScanRequestedEpoch = NOT_REQUESTED;
    private long mempoolScanRequestedEpoch = NOT_REQUESTED;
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

    //synchronized so that once this returns, a scan it cancels can no longer take updates or complete the subscription
    public synchronized void invalidateInFlightScans() {
        scanEpoch.incrementAndGet();
    }

    public boolean isHistoricalComplete() {
        return historicalComplete;
    }

    /**
     * Discards the updates that a historical scan about to start will cover: all of them, except for new blocks if it ends at a height.
     */
    public synchronized void beginHistoricalScan(Integer endHeight, BooleanSupplier cancelled) {
        if(!cancelled.getAsBoolean() && !historicalComplete) {
            if(endHeight == null) {
                pendingFromBlockHeight = null;
            }
            pendingMempoolTxids = null;
        }
    }

    /**
     * Starts recording mempool updates. Those before this are covered by the scan of the whole mempool that is about to start.
     */
    public synchronized void beginHistoricalMempoolScan(BooleanSupplier cancelled) {
        if(!cancelled.getAsBoolean() && !historicalComplete) {
            pendingMempoolTxids = new ArrayList<>();
        }
    }

    /**
     * Records an update for new blocks, to be taken by the historical scan if it has not completed, or else by a live scan.
     * @return true if a live scan should be started to take it, or false if one is already waiting to
     */
    public synchronized boolean addBlocksUpdate(int fromBlockHeight) {
        pendingFromBlockHeight = pendingFromBlockHeight == null ? fromBlockHeight : Math.min(pendingFromBlockHeight, fromBlockHeight);
        //a scan requested in an earlier epoch has been cancelled
        if(!historicalComplete || blocksScanRequestedEpoch == scanEpoch.get()) {
            return false;
        }

        blocksScanRequestedEpoch = scanEpoch.get();
        return true;
    }

    /**
     * Records an update for new mempool transactions, to be taken by the historical scan if it has not completed, or else by a live scan.
     * @return true if a live scan should be started to take it, or false if one is already waiting to
     */
    public synchronized boolean addMempoolUpdate(Set<Sha256Hash> txids) {
        if(pendingMempoolTxids != null) {
            pendingMempoolTxids.add(txids);
        }
        if(!historicalComplete || mempoolScanRequestedEpoch == scanEpoch.get()) {
            return false;
        }

        mempoolScanRequestedEpoch = scanEpoch.get();
        return true;
    }

    /**
     * Takes the updates for new blocks for a live scan.
     * @return the lowest height of the new blocks, or null if there are none or the scan was cancelled
     */
    public synchronized Integer takeBlocksUpdate(BooleanSupplier cancelled) {
        if(cancelled.getAsBoolean()) {
            return null;
        }

        blocksScanRequestedEpoch = NOT_REQUESTED;
        Integer fromBlockHeight = pendingFromBlockHeight;
        pendingFromBlockHeight = null;
        return fromBlockHeight;
    }

    /**
     * Returns the updates taken by a live scan that failed or was cancelled, to be taken by the scan that the next update starts. A scan is
     * not started for them now, as one that keeps failing would be repeated without pause.
     */
    public synchronized void returnBlocksUpdate(int fromBlockHeight) {
        pendingFromBlockHeight = pendingFromBlockHeight == null ? fromBlockHeight : Math.min(pendingFromBlockHeight, fromBlockHeight);
    }

    /**
     * Takes the updates for new mempool transactions for a live scan.
     * @return the new mempool transactions, empty if there are none or the scan was cancelled
     */
    public synchronized Set<Sha256Hash> takeMempoolUpdate(BooleanSupplier cancelled) {
        if(cancelled.getAsBoolean()) {
            return Set.of();
        }

        mempoolScanRequestedEpoch = NOT_REQUESTED;
        return takePendingMempoolTxids();
    }

    private Set<Sha256Hash> takePendingMempoolTxids() {
        if(pendingMempoolTxids == null || pendingMempoolTxids.isEmpty()) {
            return Set.of();
        }

        Set<Sha256Hash> txids = pendingMempoolTxids.size() == 1 ? pendingMempoolTxids.getFirst() : pendingMempoolTxids.stream().flatMap(Set::stream).collect(Collectors.toSet());
        pendingMempoolTxids = new ArrayList<>();
        return txids;
    }

    /**
     * Takes the updates held during the historical scan, or marks it as complete if there are none.
     * @return the held updates to scan, or null if the historical scan is complete or was cancelled
     */
    public synchronized HeldUpdates takeHeldUpdatesOrComplete(BooleanSupplier cancelled) {
        if(cancelled.getAsBoolean() || historicalComplete) {
            return null;
        }

        Integer fromBlockHeight = pendingFromBlockHeight;
        pendingFromBlockHeight = null;
        Set<Sha256Hash> txids = takePendingMempoolTxids();
        if(fromBlockHeight == null && txids.isEmpty()) {
            historicalComplete = true;
            pendingMempoolTxids = new ArrayList<>();
            return null;
        }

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
