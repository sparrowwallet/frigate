package com.sparrowwallet.frigate.index;

import com.google.common.util.concurrent.ThreadFactoryBuilder;
import com.sparrowwallet.drongo.protocol.Sha256Hash;
import com.sparrowwallet.drongo.silentpayments.SilentPaymentScanAddress;
import com.sparrowwallet.frigate.SubscriptionStatus;
import com.sparrowwallet.frigate.electrum.SilentPaymentAddressSubscription;
import com.sparrowwallet.frigate.electrum.SilentPaymentsNotification;
import com.sparrowwallet.frigate.electrum.SilentPaymentsSubscription;
import com.sparrowwallet.frigate.electrum.SilentPaymentsTxEntry;
import com.sparrowwallet.frigate.io.Config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

public class IndexQuerier {
    private static final Logger log = LoggerFactory.getLogger(IndexQuerier.class);

    public static final double PROGRESS_COMPLETE = 1.0d;
    //a scan of a new block's rows should take milliseconds, so one taking this long is scanning far more than it should
    private static final long SLOW_BLOCK_SCAN_MILLIS = 5000;

    private static final int MAX_HISTORICAL_SCANS = 10;
    private static final int LIVE_BLOCKS_SCAN_THREADS = 10;

    private final Index blocksIndex;
    private final Index mempoolIndex;
    private final HistoricalScanMetrics metrics;
    private final ScheduledExecutorService metricsExecutor;
    private final AtomicInteger lastSlowScanLoggedHeight = new AtomicInteger(-1);
    private final HistoricalScanQueue historicalScans;
    //separate from the historical scans, so that live scans do not wait for a place among them
    private final ExecutorService liveBlocksPool = Executors.newFixedThreadPool(LIVE_BLOCKS_SCAN_THREADS, newThreadFactory("IndexBlocksQuery-%d"));
    //separate again, as scans of blocks can wait for a new block to be written, which waits for running historical scans
    //a single thread, as the mempool index runs one query at a time
    private final ExecutorService mempoolExecutor = Executors.newSingleThreadExecutor(newThreadFactory("IndexMempoolQuery-%d"));

    public IndexQuerier(Index blocksIndex, Index mempoolIndex) {
        this.blocksIndex = blocksIndex;
        this.mempoolIndex = mempoolIndex;
        this.historicalScans = new HistoricalScanQueue(Executors.newFixedThreadPool(MAX_HISTORICAL_SCANS, newThreadFactory("IndexQuery-%d")),
                MAX_HISTORICAL_SCANS, Config.get().getLimits().getMaxScansPerIp());

        if(Config.get().getScan().isMetricsEnabled()) {
            this.metrics = new HistoricalScanMetrics();
            this.metricsExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new ThreadFactoryBuilder().setNameFormat("IndexQueryMetrics-%d").build().newThread(r);
                t.setDaemon(true);
                return t;
            });
            this.metricsExecutor.scheduleAtFixedRate(this::emitMetrics, 1, 1, TimeUnit.HOURS);
        } else {
            this.metrics = null;
            this.metricsExecutor = null;
        }
    }

    private static ThreadFactory newThreadFactory(String nameFormat) {
        return new ThreadFactoryBuilder().setNameFormat(nameFormat).setDaemon(true).build();
    }

    private void emitMetrics() {
        try {
            metrics.format(metrics.snapshotAndReset()).ifPresent(log::info);
        } catch(Throwable t) {
            log.warn("Failed to emit scan metrics", t);
        }
    }

    public void close() {
        if(metricsExecutor != null) {
            metricsExecutor.shutdownNow();
        }
    }

    public void startHistoryScan(SilentPaymentScanAddress scanAddress, Integer startHeight, Integer endHeight, SilentPaymentAddressSubscription subscription, WeakReference<SubscriptionStatus> subscriptionStatusRef, boolean isHistorical) {
        BooleanSupplier cancelled = subscription.captureScanCancellation();
        Runnable scan = () -> {
            long startMillis = isHistorical ? System.currentTimeMillis() : 0L;
            try {
                SilentPaymentsSubscription notificationSubscription = new SilentPaymentsSubscription(scanAddress.toString(), subscription.getLabels().toArray(new Integer[0]), subscription.getStartHeight());
                if(isHistorical) {
                    subscription.beginHistoricalScan(endHeight, cancelled);
                }
                long blocksStartNanos = System.nanoTime();
                List<SilentPaymentsTxEntry> history = new ArrayList<>(
                        queryBlocks(scanAddress, startHeight, endHeight, subscriptionStatusRef, notificationSubscription, cancelled, isHistorical));
                if(!isHistorical) {
                    logSlowBlockScan(startHeight, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - blocksStartNanos));
                }
                if(isHistorical) {
                    subscription.beginHistoricalMempoolScan(cancelled);
                }
                try {
                    history.addAll(getMempoolHistory(scanAddress, null, subscriptionStatusRef, notificationSubscription, cancelled));
                } catch(Throwable t) {
                    if(isHistorical) {
                        throw t;
                    }
                    //the transactions found in the new blocks can still be sent
                    log.error("Mempool scan failed for " + scanAddress, t);
                }
                long scanDurationMillis = isHistorical ? System.currentTimeMillis() - startMillis : 0L;

                boolean wasCancelled = cancelled.getAsBoolean();
                if(!wasCancelled && (isHistorical || !history.isEmpty())) {
                    SubscriptionStatus.notifySilentPayments(subscriptionStatusRef, new SilentPaymentsNotification(notificationSubscription, PROGRESS_COMPLETE, new ArrayList<>(history)));
                }
                if(!wasCancelled && isHistorical) {
                    scanHeldUpdates(scanAddress, subscription, subscriptionStatusRef, notificationSubscription, cancelled);
                    if(metrics != null) {
                        metrics.record(history.size(), scanDurationMillis);
                    }
                }
            } catch(Throwable t) {
                log.error("History scan task failed for " + scanAddress + " (start=" + startHeight + ", end=" + endHeight + ", isHistorical=" + isHistorical + ")", t);
                if(isHistorical && !cancelled.getAsBoolean()) {
                    disconnect(subscriptionStatusRef);
                }
            }
        };

        if(isHistorical) {
            submitHistoricalScan(scan, subscriptionStatusRef, cancelled);
        } else {
            liveBlocksPool.submit(scan);
        }
    }

    private void submitHistoricalScan(Runnable scan, WeakReference<SubscriptionStatus> subscriptionStatusRef, BooleanSupplier cancelled) {
        SubscriptionStatus subscriptionStatus = subscriptionStatusRef.get();
        if(subscriptionStatus != null) {
            historicalScans.submit(subscriptionStatus.getScanClient(), () -> cancelled.getAsBoolean() || !isConnected(subscriptionStatusRef), scan);
        }
    }

    /**
     * Drops the scans a closed session has waiting.
     */
    public void sessionClosed(SubscriptionStatus subscriptionStatus) {
        historicalScans.dropCancelled(subscriptionStatus.getScanClient());
    }

    private static boolean isConnected(WeakReference<SubscriptionStatus> subscriptionStatusRef) {
        SubscriptionStatus subscriptionStatus = subscriptionStatusRef.get();
        return subscriptionStatus != null && subscriptionStatus.isConnected();
    }

    public void startMempoolScan(SilentPaymentScanAddress scanAddress, Integer startHeight, Integer endHeight, Set<Sha256Hash> mempoolTxids, SilentPaymentAddressSubscription subscription, WeakReference<SubscriptionStatus> subscriptionStatusRef) {
        BooleanSupplier cancelled = subscription.captureScanCancellation();
        mempoolExecutor.submit(() -> {
            try {
                SilentPaymentsSubscription notificationSubscription = new SilentPaymentsSubscription(scanAddress.toString(), subscription.getLabels().toArray(new Integer[0]), subscription.getStartHeight());
                List<SilentPaymentsTxEntry> mempoolHistory = getMempoolHistory(scanAddress, mempoolTxids, subscriptionStatusRef, notificationSubscription, cancelled);

                if(!cancelled.getAsBoolean() && !mempoolHistory.isEmpty()) {
                    SubscriptionStatus.notifySilentPayments(subscriptionStatusRef, new SilentPaymentsNotification(notificationSubscription, PROGRESS_COMPLETE, new ArrayList<>(mempoolHistory)));
                }
            } catch(Throwable t) {
                log.error("Mempool scan task failed for " + scanAddress, t);
            }
        });
    }

    /**
     * Scans the live updates held during a historical scan, which is complete once there are no more of them. These scans are not logged
     * if slow, as the heights they start from differ between subscriptions.
     */
    private void scanHeldUpdates(SilentPaymentScanAddress scanAddress, SilentPaymentAddressSubscription subscription, WeakReference<SubscriptionStatus> subscriptionStatusRef,
                                 SilentPaymentsSubscription notificationSubscription, BooleanSupplier cancelled) {
        SilentPaymentAddressSubscription.HeldUpdates held;
        while((held = subscription.takeHeldUpdatesOrComplete(cancelled)) != null) {
            List<SilentPaymentsTxEntry> history = new ArrayList<>();
            if(held.fromBlockHeight() != null) {
                //the historical scan may already have sent transactions from the first of these blocks
                int fromBlockHeight = Math.max(held.fromBlockHeight(), subscription.getHighestBlockHeight() + 1);
                history.addAll(queryBlocks(scanAddress, fromBlockHeight, null, subscriptionStatusRef, notificationSubscription, cancelled, false));
            }
            history.addAll(getMempoolHistory(scanAddress, held.mempoolTxids(), subscriptionStatusRef, notificationSubscription, cancelled));

            if(!cancelled.getAsBoolean() && !history.isEmpty()) {
                SubscriptionStatus.notifySilentPayments(subscriptionStatusRef, new SilentPaymentsNotification(notificationSubscription, PROGRESS_COMPLETE, history));
            }
        }
    }

    /**
     * Disconnects the session that requested a failed historical scan, if it is still alive. The client cannot be told that the scan failed,
     * so this has it reconnect and subscribe again, rather than leaving it without the results or telling it that they are complete.
     */
    private static void disconnect(WeakReference<SubscriptionStatus> subscriptionStatusRef) {
        SubscriptionStatus subscriptionStatus = subscriptionStatusRef.get();
        if(subscriptionStatus != null) {
            subscriptionStatus.disconnect();
        }
    }

    /**
     * Warns of a scan of new blocks that took far longer than their rows should, at most once per start height: every subscription
     * scans the same blocks, and a line per subscription would reveal how many there are.
     */
    private void logSlowBlockScan(Integer startHeight, long millis) {
        if(millis >= SLOW_BLOCK_SCAN_MILLIS && startHeight != null && lastSlowScanLoggedHeight.getAndSet(startHeight) != startHeight) {
            log.warn("Silent payments scan of new blocks from height " + startHeight + " took " + millis + "ms");
        }
    }

    private List<SilentPaymentsTxEntry> getMempoolHistory(SilentPaymentScanAddress scanAddress, Set<Sha256Hash> mempoolTxids, WeakReference<SubscriptionStatus> subscriptionStatusRef, SilentPaymentsSubscription notificationSubscription, BooleanSupplier cancelled) {
        List<SilentPaymentsTxEntry> mempoolHistory = queryMempool(scanAddress, mempoolTxids, subscriptionStatusRef, notificationSubscription, cancelled);
        SubscriptionStatus subscriptionStatus = subscriptionStatusRef.get();
        if(subscriptionStatus != null && subscriptionStatus.getSilentPaymentsMempoolTxids(scanAddress.toString()) != null) {
            mempoolHistory.removeIf(txEntry -> subscriptionStatus.getSilentPaymentsMempoolTxids(scanAddress.toString()).contains(Sha256Hash.wrap(txEntry.tx_hash)));
        }

        return mempoolHistory;
    }

    List<SilentPaymentsTxEntry> queryBlocks(SilentPaymentScanAddress scanAddress, Integer startHeight, Integer endHeight, WeakReference<SubscriptionStatus> subscriptionStatusRef,
                                            SilentPaymentsSubscription notificationSubscription, BooleanSupplier cancelled, boolean isHistorical) {
        return blocksIndex.getHistoryAsync(scanAddress, notificationSubscription, startHeight, endHeight, null, subscriptionStatusRef, cancelled, isHistorical);
    }

    List<SilentPaymentsTxEntry> queryMempool(SilentPaymentScanAddress scanAddress, Set<Sha256Hash> mempoolTxids, WeakReference<SubscriptionStatus> subscriptionStatusRef,
                                             SilentPaymentsSubscription notificationSubscription, BooleanSupplier cancelled) {
        return mempoolIndex.getHistoryAsync(scanAddress, notificationSubscription, null, null, mempoolTxids, subscriptionStatusRef, cancelled, false);
    }
}
