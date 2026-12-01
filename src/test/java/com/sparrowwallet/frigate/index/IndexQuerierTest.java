package com.sparrowwallet.frigate.index;

import com.sparrowwallet.drongo.Utils;
import com.sparrowwallet.drongo.crypto.ECKey;
import com.sparrowwallet.drongo.protocol.Sha256Hash;
import com.sparrowwallet.drongo.silentpayments.SilentPaymentScanAddress;
import com.sparrowwallet.frigate.SubscriptionStatus;
import com.sparrowwallet.frigate.electrum.SilentPaymentAddressSubscription;
import com.sparrowwallet.frigate.electrum.SilentPaymentsNotification;
import com.sparrowwallet.frigate.electrum.SilentPaymentsSubscription;
import com.sparrowwallet.frigate.electrum.SilentPaymentsTxEntry;
import com.sparrowwallet.frigate.io.Config;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

public class IndexQuerierTest {
    private static final SilentPaymentScanAddress ADDRESS = SilentPaymentScanAddress.from(
            ECKey.fromPrivate(Utils.hexToBytes("df80725d72aa91f09bf1961e78743b0b0a1b48c3218e369eb7ed08dfe857907b")),
            ECKey.fromPublicOnly(Utils.hexToBytes("03ef6df342883059d5261e12b865b51a3d1761e6b51736fbd9936ce385b5d8005c")));
    private static final Sha256Hash TXID = Sha256Hash.of(new byte[] {1});

    private final SilentPaymentAddressSubscription subscription = new SilentPaymentAddressSubscription(ADDRESS, Set.of(0), 100);
    private final RecordingStatus status = new RecordingStatus();
    private final WeakReference<SubscriptionStatus> statusRef = new WeakReference<>(status);
    private BlockingIndexQuerier querier;

    @BeforeEach
    public void setUp() {
        Config.setInstance(new Config());
        querier = new BlockingIndexQuerier();
    }

    @AfterEach
    public void tearDown() {
        querier.release.countDown();
        querier.close();
        Config.setInstance(null);
    }

    @Test
    public void updatesDuringHistoricalScanFollowIt() throws Exception {
        startBlockedScan(null);
        assertTrue(subscription.holdBlocksUpdate(202));
        assertTrue(subscription.holdBlocksUpdate(203));
        querier.duringMempoolScan = () -> subscription.holdMempoolUpdate(Set.of(TXID));
        querier.release.countDown();

        await(subscription::isHistoricalComplete);
        //the historical scan's result is first, and the block at height 202 that it found is not scanned again
        assertEquals(List.of("blocks 100-null", "mempool all", "blocks 203-null", "mempool [" + TXID + "]"), querier.queries);
        assertEquals(List.of(List.of(202), List.of(203, 0)), status.heights());
        assertTrue(status.notifications.stream().allMatch(notification -> notification.progress() == IndexQuerier.PROGRESS_COMPLETE));
        assertFalse(subscription.holdBlocksUpdate(204));
        assertFalse(subscription.holdMempoolUpdate(Set.of(TXID)));
    }

    @Test
    public void updatesBeforeHistoricalScanStartsAreCoveredByIt() throws Exception {
        subscription.holdBlocksUpdate(150);
        subscription.holdMempoolUpdate(Set.of(TXID));
        startBlockedScan(null);
        querier.release.countDown();

        await(subscription::isHistoricalComplete);
        assertEquals(List.of("blocks 100-null", "mempool all"), querier.queries);
    }

    @Test
    public void newBlocksAreScannedAfterHistoricalScanOfClosedRange() throws Exception {
        subscription.holdBlocksUpdate(250);
        startBlockedScan(210);
        querier.release.countDown();

        await(subscription::isHistoricalComplete);
        assertEquals(List.of("blocks 100-210", "mempool all", "blocks 250-null"), querier.queries);
    }

    @Test
    public void cancelledHistoricalScanDoesNotCompleteOrNotify() throws Exception {
        startBlockedScan(null);
        subscription.holdBlocksUpdate(203);
        subscription.invalidateInFlightScans();
        querier.release.countDown();

        await(() -> querier.queries.size() == 2);
        Thread.sleep(200);
        assertFalse(subscription.isHistoricalComplete());
        assertTrue(status.notifications.isEmpty());
        //the held block is still held for the scan that replaces it
        assertEquals(203, subscription.takeHeldUpdatesOrComplete(subscription.captureScanCancellation()).fromBlockHeight());
    }

    @Test
    public void failedBlocksScanDisconnects() throws Exception {
        startBlockedScan(null);
        querier.blocksScanError = new IllegalStateException("test");
        querier.release.countDown();

        await(() -> status.disconnected);
        assertTrue(status.notifications.isEmpty());
        assertFalse(subscription.isHistoricalComplete());
    }

    @Test
    public void failedMempoolScanDisconnects() throws Exception {
        startBlockedScan(null);
        querier.mempoolScanError = new OutOfMemoryError("test");
        querier.release.countDown();

        await(() -> status.disconnected);
        assertTrue(status.notifications.isEmpty());
        assertFalse(subscription.isHistoricalComplete());
    }

    @Test
    public void failedHeldUpdatesScanDisconnects() throws Exception {
        startBlockedScan(null);
        querier.duringMempoolScan = () -> {
            subscription.holdMempoolUpdate(Set.of(TXID));
            querier.heldMempoolScanError = new IllegalStateException("test");
        };
        querier.release.countDown();

        await(() -> status.disconnected);
        assertEquals(List.of(List.of(202)), status.heights());
        assertFalse(subscription.isHistoricalComplete());
    }

    @Test
    public void failedLiveScanDoesNotDisconnect() throws Exception {
        querier.mempoolScanError = new OutOfMemoryError("test");
        querier.startHistoryScan(ADDRESS, 203, null, subscription, statusRef, false);

        //the transactions found in the new blocks are still sent
        await(() -> !status.notifications.isEmpty());
        assertEquals(List.of(List.of(203)), status.heights());
        assertFalse(status.disconnected);
    }

    @Test
    public void scanOfCompletedSubscriptionDoesNotHoldUpdates() {
        BooleanSupplier cancelled = subscription.captureScanCancellation();
        assertNull(subscription.takeHeldUpdatesOrComplete(cancelled));
        assertTrue(subscription.isHistoricalComplete());

        //another scan of the same subscription starts, and is cancelled by a reorg, which starts no rescan as the subscription is complete
        subscription.beginHistoricalScan(null, cancelled);
        subscription.invalidateInFlightScans();
        assertFalse(subscription.holdBlocksUpdate(204));
        assertFalse(subscription.holdMempoolUpdate(Set.of(TXID)));
    }

    @Test
    public void cancelledHistoricalScanThatFailsDoesNotDisconnect() throws Exception {
        startBlockedScan(null);
        subscription.holdBlocksUpdate(203);
        subscription.invalidateInFlightScans();
        querier.blocksScanError = new OutOfMemoryError("test");
        querier.release.countDown();

        Thread.sleep(200);
        assertFalse(status.disconnected);
        assertEquals(List.of("blocks 100-null"), querier.queries);
        assertTrue(subscription.holdBlocksUpdate(204));
    }

    @Test
    public void liveScanDoesNotWaitForHistoricalScans() throws Exception {
        for(int i = 0; i < 20; i++) {
            querier.startHistoryScan(ADDRESS, 100, null, subscription, statusRef, true);
        }
        await(() -> historicalScanCount() == Config.LimitsConfig.DEFAULT_MAX_SCANS_PER_IP);

        querier.startHistoryScan(ADDRESS, 203, null, subscription, statusRef, false);
        await(() -> querier.queries.contains("blocks 203-null"));
        assertEquals(Config.LimitsConfig.DEFAULT_MAX_SCANS_PER_IP, historicalScanCount());
    }

    @Test
    public void mempoolScanDoesNotWaitForBlocksScans() throws Exception {
        //scans of blocks can all be held up by a block waiting to be written
        querier.blockLiveScans = true;
        for(int i = 0; i < 20; i++) {
            querier.startHistoryScan(ADDRESS, 203, null, subscription, statusRef, false);
        }
        assertTrue(querier.started.await(5, TimeUnit.SECONDS));

        querier.startMempoolScan(ADDRESS, null, null, Set.of(TXID), subscription, statusRef);
        await(() -> querier.queries.contains("mempool [" + TXID + "]"));
    }

    private long historicalScanCount() {
        return querier.queries.stream().filter("blocks 100-null"::equals).count();
    }

    private void startBlockedScan(Integer endHeight) throws InterruptedException {
        querier.startHistoryScan(ADDRESS, 100, endHeight, subscription, statusRef, true);
        assertTrue(querier.started.await(5, TimeUnit.SECONDS));
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while(!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertTrue(condition.getAsBoolean());
    }

    /** Finds a transaction in block 202 when scanning all blocks, one at the start of any later blocks scan, and each mempool transaction requested. */
    private static class BlockingIndexQuerier extends IndexQuerier {
        private final List<String> queries = new CopyOnWriteArrayList<>();
        private final CountDownLatch started = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);
        private volatile Runnable duringMempoolScan = () -> {};
        private volatile boolean blockLiveScans;
        private volatile Throwable blocksScanError;
        private volatile Throwable mempoolScanError;
        private volatile Throwable heldMempoolScanError;

        BlockingIndexQuerier() {
            super(null, null);
        }

        @Override
        List<SilentPaymentsTxEntry> queryBlocks(SilentPaymentScanAddress scanAddress, Integer startHeight, Integer endHeight, WeakReference<SubscriptionStatus> subscriptionStatusRef,
                                                SilentPaymentsSubscription notificationSubscription, BooleanSupplier cancelled, boolean isHistorical) {
            queries.add("blocks " + startHeight + "-" + endHeight);
            if(isHistorical || blockLiveScans) {
                started.countDown();
                try {
                    release.await();
                } catch(InterruptedException e) {
                    throw new IllegalStateException(e);
                }
                throwIfSet(blocksScanError);
            }
            return List.of(new SilentPaymentsTxEntry(isHistorical ? 202 : startHeight, Sha256Hash.of(new byte[] {startHeight.byteValue()}).toString(), ""));
        }

        @Override
        List<SilentPaymentsTxEntry> queryMempool(SilentPaymentScanAddress scanAddress, Set<Sha256Hash> mempoolTxids, WeakReference<SubscriptionStatus> subscriptionStatusRef,
                                                 SilentPaymentsSubscription notificationSubscription, BooleanSupplier cancelled) {
            if(mempoolTxids == null) {
                queries.add("mempool all");
                duringMempoolScan.run();
                throwIfSet(mempoolScanError);
                return new ArrayList<>();
            }
            if(!mempoolTxids.isEmpty()) {
                queries.add("mempool " + mempoolTxids);
            }
            throwIfSet(heldMempoolScanError);
            return new ArrayList<>(mempoolTxids.stream().map(txid -> new SilentPaymentsTxEntry(0, txid.toString(), "")).toList());
        }
    }

    private static void throwIfSet(Throwable throwable) {
        switch(throwable) {
            case null -> {}
            case Error error -> throw error;
            case RuntimeException exception -> throw exception;
            default -> throw new IllegalArgumentException(throwable);
        }
    }

    private class RecordingStatus implements SubscriptionStatus {
        private final List<SilentPaymentsNotification> notifications = new CopyOnWriteArrayList<>();
        private volatile boolean disconnected;

        private List<List<Integer>> heights() {
            return notifications.stream().map(notification -> notification.history().stream().map(SilentPaymentsTxEntry::getHeight).toList()).toList();
        }

        @Override
        public boolean isConnected() {
            return true;
        }

        @Override
        public Object getScanClient() {
            return this;
        }

        @Override
        public boolean isHeadersSubscribed() {
            return false;
        }

        @Override
        public boolean isScriptHashSubscribed(String scriptHash) {
            return false;
        }

        @Override
        public boolean isSilentPaymentsAddressSubscribed(String silentPaymentsAddress) {
            return true;
        }

        @Override
        public Set<Sha256Hash> getSilentPaymentsMempoolTxids(String silentPaymentsAddress) {
            return Set.of();
        }

        @Override
        public void notifySilentPayments(SilentPaymentsNotification notification) {
            notification.history().forEach(entry -> subscription.accumulateMaxBlockHeight(entry.getHeight()));
            notifications.add(notification);
        }

        @Override
        public void disconnect() {
            disconnected = true;
        }
    }
}
