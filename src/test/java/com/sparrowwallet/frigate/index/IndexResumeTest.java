package com.sparrowwallet.frigate.index;

import com.google.common.eventbus.Subscribe;
import com.sparrowwallet.drongo.crypto.ECKey;
import com.sparrowwallet.drongo.protocol.Sha256Hash;
import com.sparrowwallet.drongo.protocol.Transaction;
import com.sparrowwallet.drongo.silentpayments.SilentPaymentScanAddress;
import com.sparrowwallet.drongo.wallet.BlockTransaction;
import com.sparrowwallet.frigate.ConfigurationException;
import com.sparrowwallet.frigate.Frigate;
import com.sparrowwallet.frigate.TestFrigateHome;
import com.sparrowwallet.frigate.SubscriptionStatus;
import com.sparrowwallet.frigate.electrum.SilentPaymentsNotification;
import com.sparrowwallet.frigate.electrum.SilentPaymentsSubscription;
import com.sparrowwallet.frigate.io.Config;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.ref.Reference;
import java.lang.ref.WeakReference;
import java.math.BigInteger;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

public class IndexResumeTest {
    private static final int START_HEIGHT = 709632;

    @TempDir
    Path tempDir;

    private String previousHome;
    private final List<SilentPaymentsBlocksIndexUpdate> updates = new CopyOnWriteArrayList<>();

    @BeforeEach
    public void setUp() {
        //the index extracts the scanning extension under Frigate's home, so keep it out of the real one
        previousHome = System.getProperty(Frigate.APP_HOME_PROPERTY);
        System.setProperty(Frigate.APP_HOME_PROPERTY, TestFrigateHome.get().toString());
        Config config = new Config();
        config.getDatabase().setUrl("jdbc:duckdb:" + tempDir.resolve("frigate.duckdb"));
        Config.setInstance(config);
        Frigate.getEventBus().register(this);
    }

    @AfterEach
    public void tearDown() {
        Frigate.getEventBus().unregister(this);
        Config.setInstance(null);
        if(previousHome == null) {
            System.clearProperty(Frigate.APP_HOME_PROPERTY);
        } else {
            System.setProperty(Frigate.APP_HOME_PROPERTY, previousHome);
        }
    }

    @Subscribe
    public void blocksIndexUpdate(SilentPaymentsBlocksIndexUpdate update) {
        updates.add(update);
    }

    private static Map<BlockTransaction, byte[]> block(int height, int nonce) {
        Transaction tx = new Transaction();
        tx.setLocktime(nonce);
        BlockTransaction blkTx = new BlockTransaction(tx.getTxId(), height, null, 0L, tx, null);
        return Map.of(blkTx, new byte[33]);
    }

    @Test
    public void firstBlockAfterRestartReportsOnlyItself() {
        Index index = new Index(START_HEIGHT, false, 1000);
        index.addToIndex(969302, Sha256Hash.ZERO_HASH.getBytes(), block(969302, 1));
        index.close();
        updates.clear();

        //a restart with the index up to date: nothing is caught up before the next block arrives
        Index restarted = new Index(START_HEIGHT, false, 1000);
        try {
            restarted.addToIndex(969303, Sha256Hash.ZERO_HASH.getBytes(), block(969303, 2));
        } finally {
            restarted.close();
        }

        assertEquals(1, updates.size());
        assertEquals(969303, updates.getFirst().fromBlockHeight());
        assertEquals(969303, updates.getFirst().toBlockHeight());
    }

    @Test
    public void failedScanThrowsUnlessCancelled() {
        SilentPaymentScanAddress address = SilentPaymentScanAddress.from(ECKey.fromPrivate(BigInteger.TWO), ECKey.fromPublicOnly(ECKey.fromPrivate(BigInteger.TEN)));
        SilentPaymentsSubscription subscription = new SilentPaymentsSubscription(address.toString(), new Integer[] {0}, START_HEIGHT);
        SubscriptionStatus status = new SubscribedStatus();
        WeakReference<SubscriptionStatus> statusRef = new WeakReference<>(status);
        Index index = new Index(START_HEIGHT, false, 1000);
        assertTrue(index.getHistoryAsync(address, subscription, START_HEIGHT, null, null, statusRef, () -> false, false).isEmpty());

        //reads fail once the index is closed
        index.close();
        assertThrows(IllegalStateException.class, () -> index.getHistoryAsync(address, subscription, START_HEIGHT, null, null, statusRef, () -> false, false));
        assertTrue(index.getHistoryAsync(address, subscription, START_HEIGHT, null, null, statusRef, () -> true, false).isEmpty());
        Reference.reachabilityFence(status);
    }

    @Test
    public void gpuBackendWithoutGpuIsRejected() throws Exception {
        //stands in for the extension's function on a machine without a GPU
        try(Connection connection = DriverManager.getConnection(Config.get().getDatabase().getUrl()); Statement statement = connection.createStatement()) {
            statement.execute("CREATE MACRO ufsecp_backend() AS 'cpu'");
        }

        Config.get().getScan().setComputeBackend("GPU");
        ConfigurationException e = assertThrows(ConfigurationException.class, () -> new Index(START_HEIGHT, false, 1000));
        assertTrue(e.getMessage().startsWith("No GPU detected"), e.getMessage());

        Config.get().getScan().setComputeBackend("AUTO");
        new Index(START_HEIGHT, false, 1000).close();
    }

    @Test
    public void failedWriteLeavesNothingWritten() throws Exception {
        Index index = new Index(START_HEIGHT, false, 1000);
        try {
            index.addToIndex(969302, Sha256Hash.ZERO_HASH.getBytes(), block(969302, 1));

            //the second transaction cannot be read, so the block's write fails after the first was appended
            Map<BlockTransaction, byte[]> transactions = new java.util.LinkedHashMap<>(block(969303, 2));
            transactions.put(new BlockTransaction(Sha256Hash.of(new byte[] {3}), 969303, null, 0L, null, null), new byte[33]);
            assertThrows(RuntimeException.class, () -> index.addToIndex(969303, Sha256Hash.of(new byte[] {1}).getBytes(), transactions));

            assertEquals(969302, index.getLastBlockIndexed());
            assertArrayEquals(Sha256Hash.ZERO_HASH.getBytes(), index.getLastBlockHash());
        } finally {
            index.close();
        }
        assertEquals(List.of(969302), getTweakHeights());
    }

    @Test
    public void removalAboveTheMarkerDoesNotRaiseIt() throws Exception {
        Index index = new Index(START_HEIGHT, false, 1000);
        try {
            index.addToIndex(969302, Sha256Hash.ZERO_HASH.getBytes(), block(969302, 1));
            index.removeFromIndex(969310, Sha256Hash.of(new byte[] {9}).getBytes());
            assertEquals(969302, index.getLastBlockIndexed());
            assertArrayEquals(Sha256Hash.ZERO_HASH.getBytes(), index.getLastBlockHash());
            assertEquals(969302, index.getLastIndexedBlock().height());

            //a removal at or below the marker lowers it, naming the block below with the hash given
            byte[] hash = Sha256Hash.of(new byte[] {1}).getBytes();
            index.removeFromIndex(969302, hash);
            assertEquals(969301, index.getLastIndexedBlock().height());
            assertArrayEquals(hash, index.getLastIndexedBlock().hash());

            //an unknown hash turns off the hash checks until the next block is written
            index.removeFromIndex(969301, null);
            assertEquals(969300, index.getLastBlockIndexed());
            assertNull(index.getLastIndexedBlock());
        } finally {
            index.close();
        }
        assertEquals(List.of(), getTweakHeights());
    }

    private List<Integer> getTweakHeights() throws Exception {
        List<Integer> heights = new java.util.ArrayList<>();
        try(Connection connection = DriverManager.getConnection(Config.get().getDatabase().getUrl()); Statement statement = connection.createStatement();
            java.sql.ResultSet resultSet = statement.executeQuery("SELECT height FROM tweak ORDER BY height")) {
            while(resultSet.next()) {
                heights.add(resultSet.getInt(1));
            }
        }
        return heights;
    }

    private static class SubscribedStatus implements SubscriptionStatus {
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
        public void notifySilentPayments(SilentPaymentsNotification notification) {}

        @Override
        public void disconnect() {}
    }
}
