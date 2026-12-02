package com.sparrowwallet.frigate.electrum;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.IThrowableProxy;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import com.sparrowwallet.drongo.Utils;
import com.sparrowwallet.drongo.crypto.ECKey;
import com.sparrowwallet.drongo.protocol.Sha256Hash;
import com.sparrowwallet.drongo.silentpayments.SilentPaymentScanAddress;
import com.sparrowwallet.frigate.bitcoind.BlockReorgSyncComplete;
import com.sparrowwallet.frigate.bitcoind.BlockReorgSyncStart;
import com.sparrowwallet.frigate.index.SilentPaymentsBlocksIndexUpdate;
import com.sparrowwallet.frigate.index.SilentPaymentsMempoolIndexAdded;
import com.sparrowwallet.frigate.io.Config;
import com.sparrowwallet.frigate.io.SslUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Path;
import java.security.KeyStore;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import static com.sparrowwallet.frigate.electrum.FakeElectrumBackend.await;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests a single session's RequestHandler wired directly to a test client, over plain TCP or TLS, for behaviour that needs direct
 * access to the session: silent payments delivery and slow client disconnection.
 */
public class RequestHandlerTest {
    private static final String SCAN_PRIVATE_KEY = "df80725d72aa91f09bf1961e78743b0b0a1b48c3218e369eb7ed08dfe857907b";
    private static final String SPEND_PUBLIC_KEY = "03ef6df342883059d5261e12b865b51a3d1761e6b51736fbd9936ce385b5d8005c";
    private static final String KEYSTORE_PASSWORD = "changeit";
    private static final int NOTIFICATION_QUEUE_SIZE = 50;

    @TempDir
    static Path tempDir;
    private static SSLContext serverSslContext;

    private FakeElectrumBackend backend;
    private ServerSocket listener;
    private TestElectrumClient client;
    private RequestHandler handler;
    private Thread handlerThread;
    private final RecordingIndexQuerier indexQuerier = new RecordingIndexQuerier();
    private List<com.sparrowwallet.frigate.io.Subnet> excludedSubnets = List.of();

    @BeforeAll
    public static void createCertificate() throws Exception {
        File keystore = tempDir.resolve("test.p12").toFile();
        String keytool = Path.of(System.getProperty("java.home"), "bin", "keytool").toString();
        Process process = new ProcessBuilder(keytool, "-genkeypair", "-alias", "test", "-keyalg", "EC", "-groupname", "secp256r1", "-dname", "CN=localhost",
                "-validity", "1", "-storetype", "PKCS12", "-keystore", keystore.getAbsolutePath(), "-storepass", KEYSTORE_PASSWORD, "-keypass", KEYSTORE_PASSWORD)
                .redirectErrorStream(true).start();
        assertTrue(process.waitFor(60, TimeUnit.SECONDS) && process.exitValue() == 0, "keytool failed: " + new String(process.getInputStream().readAllBytes()));

        KeyStore keyStore = KeyStore.getInstance("PKCS12");
        try(InputStream in = new FileInputStream(keystore)) {
            keyStore.load(in, KEYSTORE_PASSWORD.toCharArray());
        }
        KeyManagerFactory keyManagerFactory = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keyManagerFactory.init(keyStore, KEYSTORE_PASSWORD.toCharArray());
        serverSslContext = SSLContext.getInstance("TLS");
        serverSslContext.init(keyManagerFactory.getKeyManagers(), null, null);
    }

    @BeforeEach
    public void setUp() throws IOException {
        backend = new FakeElectrumBackend();
        Config config = new Config();
        config.getServer().setBackendElectrumServer(backend.getUrl());
        config.getServer().setBackendRequestTimeoutSeconds(5);
        config.getLimits().setNotificationQueueSize(NOTIFICATION_QUEUE_SIZE);
        Config.setInstance(config);
    }

    @AfterEach
    public void tearDown() throws Exception {
        if(client != null) {
            client.close();
        }
        if(handlerThread != null) {
            handlerThread.join(Duration.ofSeconds(5));
        }
        if(listener != null) {
            listener.close();
        }
        backend.close();
        Config.setInstance(null);
    }

    /**
     * Connects a test client to a new session, over TLS if ssl is true.
     * @param receiveBufferSize the client's socket receive buffer size, small to make a paused client stall the session's writes
     */
    private void connect(boolean ssl, int receiveBufferSize) throws Exception {
        listener = ssl ? serverSslContext.getServerSocketFactory().createServerSocket(0, 1, InetAddress.getLoopbackAddress())
                : new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
        Socket clientSocket = ssl ? SslUtil.getTrustAllSocketFactory().createSocket() : new Socket();
        client = new TestElectrumClient(clientSocket, listener.getLocalPort(), receiveBufferSize);
        Socket serverSide = listener.accept();
        ConnectionGate gate = new ConnectionGate(10, 10, Long.MAX_VALUE, Integer.MAX_VALUE, excludedSubnets);

        handler = new RequestHandler(serverSide, null, indexQuerier, gate, gate.keyFor(serverSide.getInetAddress()),
                com.sparrowwallet.frigate.io.BackendTls.trustAll());
        handlerThread = Thread.ofVirtual().name("TestRequestHandler").start(handler);
        client.request("server.version", "TestWallet", "1.4");
    }

    private static SilentPaymentScanAddress scanAddress() {
        return SilentPaymentScanAddress.from(ECKey.fromPrivate(Utils.hexToBytes(SCAN_PRIVATE_KEY)), ECKey.fromPublicOnly(Utils.hexToBytes(SPEND_PUBLIC_KEY)));
    }

    private static SilentPaymentsNotification silentPaymentsNotification(SilentPaymentScanAddress address, int entries) {
        List<SilentPaymentsTxEntry> history = IntStream.range(0, entries)
                .mapToObj(i -> new SilentPaymentsTxEntry(100 + i, String.format("%064x", i), "02" + String.format("%064x", i))).toList();
        return new SilentPaymentsNotification(new SilentPaymentsSubscription(address.toString(), new Integer[] {0}, 0), 1.0, new ArrayList<>(history));
    }

    /** A notification from a scan of the given subscription, made at the given height, which is cancelled if the scan is. */
    private static SilentPaymentsNotification scanNotification(SilentPaymentAddressSubscription subscription, int entries, int height) {
        List<SilentPaymentsTxEntry> history = IntStream.range(0, entries)
                .mapToObj(i -> new SilentPaymentsTxEntry(height, String.format("%064x", height * 100_000 + i), "02" + String.format("%064x", i))).toList();
        return new SilentPaymentsNotification(new SilentPaymentsSubscription(subscription.getAddress().toString(), new Integer[] {0}, subscription.getStartHeight()), 1.0,
                new ArrayList<>(history), subscription.captureScanCancellation());
    }

    /**
     * Stops the client reading and blocks the session's notification writer. The client's reader may already be inside a read,
     * which consumes one more message before the pause takes effect, so two large notifications are sent: the first is consumed
     * by that read, and the second fills the socket buffers and blocks the writer.
     */
    private void stallClient(SilentPaymentScanAddress address) throws InterruptedException {
        client.pauseReading();
        handler.notifySilentPayments(silentPaymentsNotification(address, 50_000));
        handler.notifySilentPayments(silentPaymentsNotification(address, 50_000));
        Thread.sleep(500);
    }

    private SilentPaymentScanAddress subscribeSilentPayments(boolean active) {
        SilentPaymentScanAddress address = scanAddress();
        handler.subscribeSilentPaymentsAddress(address, Set.of(0), 0);
        handler.getSilentPaymentsAddressSubscription(address.toString()).setActive(active);
        return address;
    }

    @Test
    public void silentPaymentsNotificationRequiresActiveSubscription() throws Exception {
        connect(false, 0);
        SilentPaymentScanAddress address = subscribeSilentPayments(false);

        //not yet active: the subscribe response has not been sent
        handler.notifySilentPayments(silentPaymentsNotification(address, 1));
        assertNull(client.pollNotification(200, TimeUnit.MILLISECONDS));

        handler.getSilentPaymentsAddressSubscription(address.toString()).setActive(true);
        handler.notifySilentPayments(silentPaymentsNotification(address, 1));
        JsonNode notification = client.pollNotification(5, TimeUnit.SECONDS);
        assertNotNull(notification);
        assertEquals("blockchain.silentpayments.subscribe", notification.path("method").asText());
        assertEquals(1, TestElectrumClient.param(notification, 2).size());

        //no longer subscribed
        handler.unsubscribeSilentPaymentsAddress(address);
        handler.notifySilentPayments(silentPaymentsNotification(address, 1));
        assertNull(client.pollNotification(200, TimeUnit.MILLISECONDS));
    }

    @Test
    public void silentPaymentsNotificationForOtherAddressIsNotDelivered() throws Exception {
        connect(false, 0);
        subscribeSilentPayments(true);
        SilentPaymentScanAddress other = SilentPaymentScanAddress.from(ECKey.fromPrivate(Utils.hexToBytes("11".repeat(32))), ECKey.fromPublicOnly(Utils.hexToBytes(SPEND_PUBLIC_KEY)));

        handler.notifySilentPayments(silentPaymentsNotification(other, 1));

        assertNull(client.pollNotification(200, TimeUnit.MILLISECONDS));
    }

    @Test
    public void silentPaymentsNotificationAfterDisconnectIsDropped() throws Exception {
        connect(false, 0);
        SilentPaymentScanAddress address = subscribeSilentPayments(true);

        client.close();
        assertTrue(handlerThread.join(Duration.ofSeconds(5)));
        assertFalse(handler.isConnected());

        assertDoesNotThrow(() -> handler.notifySilentPayments(silentPaymentsNotification(address, 1)));
    }

    @Test
    public void batchOfSubscribesToOneAddressStartsOneScan() throws Exception {
        connect(false, 0);
        int batchSize = 5;
        List<String> requests = IntStream.range(0, batchSize).mapToObj(i -> "{\"jsonrpc\":\"2.0\",\"id\":" + (100 + i)
                + ",\"method\":\"blockchain.silentpayments.subscribe\",\"params\":[\"" + SCAN_PRIVATE_KEY + "\",\"" + SPEND_PUBLIC_KEY + "\"," + (1000 - i) + "]}").toList();

        client.sendRaw("[" + String.join(",", requests) + "]");
        client.awaitResponse(100);
        Thread.sleep(200);

        //only the last subscribe, which replaced the others, scans: from the lowest start height of the batch
        assertEquals(1, indexQuerier.scans.size());
        RecordingIndexQuerier.Scan scan = indexQuerier.scans.getFirst();
        assertEquals(1000 - batchSize + 1, scan.startHeight());
        assertSame(handler.getSilentPaymentsAddressSubscription(scanAddress().toString()), scan.subscription());
        assertTrue(scan.subscription().isActive());
    }

    @Test
    public void separateSubscribesToOneAddressEachScan() throws Exception {
        connect(false, 0);

        for(int i = 0; i < 2; i++) {
            client.request("blockchain.silentpayments.subscribe", SCAN_PRIVATE_KEY, SPEND_PUBLIC_KEY);
        }
        Thread.sleep(200);

        //the second replaces the first, whose scan it cancels, as before
        assertEquals(2, indexQuerier.scans.size());
        assertNotSame(indexQuerier.scans.get(0).subscription(), indexQuerier.scans.get(1).subscription());
    }

    /**
     * Sends five silent payments subscribes one at a time.
     * @return the milliseconds they took
     */
    private long timeSilentPaymentsSubscribes() throws Exception {
        long start = System.nanoTime();
        for(int i = 0; i < 5; i++) {
            client.request("blockchain.silentpayments.subscribe", SCAN_PRIVATE_KEY, SPEND_PUBLIC_KEY);
        }
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
    }

    @Test
    public void silentPaymentsSubscribesBeyondBucketAreDelayed() throws Exception {
        Config.get().getLimits().setSilentPaymentsSubscribeBurst(2);
        Config.get().getLimits().setSilentPaymentsSubscribeIntervalSeconds(1);
        connect(false, 0);
        long pacedBefore = ServerMetrics.getSilentPaymentsSubscribesPaced();

        //the burst covers two subscribes, and the other three wait a second each
        long elapsedMillis = timeSilentPaymentsSubscribes();

        assertTrue(elapsedMillis >= 2800 && elapsedMillis < 6000, "elapsed " + elapsedMillis + "ms");
        assertEquals(5, indexQuerier.scans.size());
        assertEquals(3, ServerMetrics.getSilentPaymentsSubscribesPaced() - pacedBefore);
    }

    @Test
    public void silentPaymentsSubscribesFromExcludedSubnetAreNotPaced() throws Exception {
        Config.get().getLimits().setSilentPaymentsSubscribeBurst(2);
        Config.get().getLimits().setSilentPaymentsSubscribeIntervalSeconds(1);
        excludedSubnets = List.of(com.sparrowwallet.frigate.io.Subnet.parse("127.0.0.1/32"), com.sparrowwallet.frigate.io.Subnet.parse("::1/128"));
        connect(false, 0);
        long pacedBefore = ServerMetrics.getSilentPaymentsSubscribesPaced();

        long elapsedMillis = timeSilentPaymentsSubscribes();

        assertTrue(elapsedMillis < 2000, "elapsed " + elapsedMillis + "ms");
        assertEquals(0, ServerMetrics.getSilentPaymentsSubscribesPaced() - pacedBefore);
    }

    @Test
    public void silentPaymentsSubscribeWithSpendKeyNotOnCurveIsRejected() throws Exception {
        connect(false, 0);

        //an x-coordinate above the field prime, and one within it that has no point on the curve
        for(String spendPublicKey : List.of("02" + "ff".repeat(32), "02" + "00".repeat(31) + "05")) {
            JsonNode response = client.request("blockchain.silentpayments.subscribe", SCAN_PRIVATE_KEY, spendPublicKey);
            assertEquals(-32602, response.path("error").path("code").asInt(), spendPublicKey);
        }

        assertEquals(0, handler.getSilentPaymentsSubscriptionCount());
        assertTrue(indexQuerier.scans.isEmpty());
    }

    @Test
    public void silentPaymentsSubscribeWithMoreLabelsThanGpuScansIsRejected() throws Exception {
        Config.get().getScan().setMaxLabels(20);
        connect(false, 0);
        List<Integer> labels = java.util.stream.IntStream.rangeClosed(1, 16).boxed().toList();

        JsonNode response = client.request("blockchain.silentpayments.subscribe", SCAN_PRIVATE_KEY, SPEND_PUBLIC_KEY, 0, labels);
        assertEquals(-32602, response.path("error").path("code").asInt());
        assertTrue(indexQuerier.scans.isEmpty());

        response = client.request("blockchain.silentpayments.subscribe", SCAN_PRIVATE_KEY, SPEND_PUBLIC_KEY, 0, labels.subList(0, 15));
        assertEquals(16, response.path("result").path("labels").size());
    }

    @Test
    public void queuedNotificationsOfReplacedSubscriptionAreNotDeliveredAfterResubscribeResponse() throws Exception {
        connect(false, 4096);
        client.request("blockchain.silentpayments.subscribe", SCAN_PRIVATE_KEY, SPEND_PUBLIC_KEY);
        SilentPaymentAddressSubscription first = handler.getSilentPaymentsAddressSubscription(scanAddress().toString());
        assertTrue(first.isActive());
        stallClientWithQueue(first);

        //the client subscribes again, as when it has cleared its cache, and its response waits behind the stalled write
        int id = client.send("blockchain.silentpayments.subscribe", SCAN_PRIVATE_KEY, SPEND_PUBLIC_KEY);
        await(() -> handler.getSilentPaymentsAddressSubscription(scanAddress().toString()) != first, "subscription to be replaced");
        client.resumeReading();
        client.awaitResponse(id);
        await(() -> handler.getNotifierQueueDepth() == 0, "notifier queue to drain");
        //writes to the client are serialized, so a notification still being written arrives before this response
        client.request("server.ping");

        List<JsonNode> received = client.getReceived();
        int response = indexOfResponse(received, id);
        //the notification already being written when the client subscribed again precedes the response; none follows it
        assertTrue(received.subList(response + 1, received.size()).stream().noneMatch(message -> message.has("method")), received.subList(response, received.size()).toString());
    }

    @Test
    public void queuedNotificationsAreDeliveredAfterReorg() throws Exception {
        connect(false, 4096);
        client.request("blockchain.silentpayments.subscribe", SCAN_PRIVATE_KEY, SPEND_PUBLIC_KEY);
        SilentPaymentAddressSubscription subscription = handler.getSilentPaymentsAddressSubscription(scanAddress().toString());
        stallClientWithQueue(subscription);

        //the reorg cancels the scans that produced the queued notifications, but they were already recorded as sent, so must still be written
        handler.blockReorgSyncStart(new BlockReorgSyncStart(200));
        client.resumeReading();
        await(() -> handler.getNotifierQueueDepth() == 0, "notifier queue to drain");
        client.request("server.ping");
        assertEquals(7, client.getReceived().stream().filter(message -> message.has("method")).count());
    }

    /**
     * Has the client stop reading after the next message, so the notifier stalls writing the second of two large notifications, with five
     * small ones from the subscription's scans queued behind it.
     */
    private void stallClientWithQueue(SilentPaymentAddressSubscription subscription) throws InterruptedException {
        client.pauseReading();
        handler.notifySilentPayments(scanNotification(subscription, 50_000, 100));
        handler.notifySilentPayments(scanNotification(subscription, 50_000, 100));
        for(int i = 0; i < 5; i++) {
            handler.notifySilentPayments(scanNotification(subscription, 1, 101 + i));
        }
        await(() -> handler.getNotifierQueueDepth() == 5, "small notifications to queue behind the stalled write");
    }

    private static int indexOfResponse(List<JsonNode> received, int id) {
        for(int i = 0; i < received.size(); i++) {
            if(id == received.get(i).path("id").asInt(-1)) {
                return i;
            }
        }
        throw new AssertionError("No response for request " + id);
    }

    @Test
    public void notificationOfCancelledScanIsNotRecordedAgainstReplacingSubscription() throws Exception {
        connect(false, 0);
        SilentPaymentAddressSubscription first = handler.subscribeSilentPaymentsAddress(scanAddress(), Set.of(0), 100);
        first.setActive(true);
        SilentPaymentsNotification late = scanNotification(first, 1, 0);

        SilentPaymentAddressSubscription second = handler.subscribeSilentPaymentsAddress(scanAddress(), Set.of(0), 100);
        second.setActive(true);
        handler.notifySilentPayments(late);

        //otherwise the replacing subscription's own scan would treat the mempool transaction as already sent
        assertTrue(second.getMempoolTxids().isEmpty());
        assertNull(client.pollNotification(200, TimeUnit.MILLISECONDS));
    }

    @Test
    public void notificationOfScanCancelledByReorgDoesNotRaiseHighestHeight() throws Exception {
        connect(false, 0);
        SilentPaymentAddressSubscription subscription = handler.subscribeSilentPaymentsAddress(scanAddress(), Set.of(0), 100);
        subscription.setActive(true);
        assertNull(subscription.takeHeldUpdatesOrComplete(subscription.captureScanCancellation()));
        SilentPaymentsNotification orphaned = scanNotification(subscription, 1, 210);

        handler.blockReorgSyncStart(new BlockReorgSyncStart(200));
        handler.notifySilentPayments(orphaned);

        //so the replacement blocks from height 200 are still scanned when they are indexed
        assertEquals(0, subscription.getHighestBlockHeight());
        assertNull(client.pollNotification(200, TimeUnit.MILLISECONDS));
    }

    @Test
    public void liveUpdatesAreHeldUntilHistoricalScanCompletes() throws Exception {
        connect(false, 0);
        SilentPaymentAddressSubscription subscription = handler.subscribeSilentPaymentsAddress(scanAddress(), Set.of(0), 100);
        subscription.setActive(true);
        Set<Sha256Hash> txids = Set.of(Sha256Hash.of(new byte[] {1}));
        BooleanSupplier cancelled = subscription.captureScanCancellation();

        subscription.beginHistoricalMempoolScan(cancelled);
        handler.silentPaymentsBlocksIndexUpdate(new SilentPaymentsBlocksIndexUpdate(201, 201, 1));
        handler.silentPaymentsBlocksIndexUpdate(new SilentPaymentsBlocksIndexUpdate(202, 202, 1));
        handler.silentPaymentsMempoolIndexAdded(new SilentPaymentsMempoolIndexAdded(txids));
        assertEquals(0, indexQuerier.blocksScans.get());
        assertEquals(0, indexQuerier.mempoolScans.get());

        assertEquals(new SilentPaymentAddressSubscription.HeldUpdates(201, txids), subscription.takeHeldUpdatesOrComplete(cancelled));
        assertFalse(subscription.isHistoricalComplete());
        assertNull(subscription.takeHeldUpdatesOrComplete(cancelled));
        assertTrue(subscription.isHistoricalComplete());

        handler.silentPaymentsBlocksIndexUpdate(new SilentPaymentsBlocksIndexUpdate(203, 203, 1));
        handler.silentPaymentsMempoolIndexAdded(new SilentPaymentsMempoolIndexAdded(txids));
        assertEquals(1, indexQuerier.blocksScans.get());
        assertEquals(1, indexQuerier.mempoolScans.get());

        //further updates are left to the scans already waiting
        handler.silentPaymentsBlocksIndexUpdate(new SilentPaymentsBlocksIndexUpdate(204, 204, 1));
        handler.silentPaymentsMempoolIndexAdded(new SilentPaymentsMempoolIndexAdded(txids));
        assertEquals(1, indexQuerier.blocksScans.get());
        assertEquals(1, indexQuerier.mempoolScans.get());
    }

    @Test
    public void reorgRescanStartsNoLowerThanSubscription() throws Exception {
        connect(false, 0);
        SilentPaymentAddressSubscription subscription = handler.subscribeSilentPaymentsAddress(scanAddress(), Set.of(0), 100);
        subscription.setActive(true);

        //a reorg cancels the scan before it has found anything, and then after it has
        for(int[] heights : new int[][] {{0, 100}, {150, 151}}) {
            subscription.accumulateMaxBlockHeight(heights[0]);
            handler.blockReorgSyncStart(new BlockReorgSyncStart(200));
            handler.blockReorgSyncComplete(new BlockReorgSyncComplete(200));
            assertEquals(heights[1], indexQuerier.scans.getLast().startHeight());
        }
    }

    @Test
    public void scansAreCountedByIpOrBySessionIfExempt() throws Exception {
        connect(false, 0);
        assertEquals(new ConnectionGate.IpKey("127.0.0.1", false), handler.getScanClient());
        RequestHandler first = handler;
        client.close();
        listener.close();

        excludedSubnets = List.of(com.sparrowwallet.frigate.io.Subnet.parse("127.0.0.1/32"), com.sparrowwallet.frigate.io.Subnet.parse("::1/128"));
        connect(false, 0);
        Object exemptClient = handler.getScanClient();
        assertNotEquals(first.getScanClient(), exemptClient);
        assertSame(exemptClient, handler.getScanClient());
        assertFalse(exemptClient instanceof ConnectionGate.IpKey);
    }

    @Test
    public void disconnectEndsSession() throws Exception {
        connect(false, 0);
        handler.disconnect();
        assertTrue(handlerThread.join(Duration.ofSeconds(5)));
        assertEquals(1, indexQuerier.sessionsClosed.get());
        assertFalse(handler.isConnected());
        assertTrue(client.awaitDisconnect(5, TimeUnit.SECONDS));
    }

    private static String silentPaymentsRequest(String id, String params) {
        return "{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"method\":\"blockchain.silentpayments.subscribe\",\"params\":" + params + "}";
    }

    @Test
    public void invalidSilentPaymentsSubscribesDoNotLogScanPrivateKey() throws Exception {
        Config.get().getLimits().setSilentPaymentsSubscribeBurst(100);
        connect(false, 0);
        String keys = "\"" + SCAN_PRIVATE_KEY + "\",\"" + SPEND_PUBLIC_KEY + "\"";
        String scanKey = "[\"" + SCAN_PRIVATE_KEY + "\",";
        List<String> invalidParams = List.of(
                scanKey + "\"zz" + SPEND_PUBLIC_KEY.substring(2) + "\"]",
                scanKey + "\"" + SPEND_PUBLIC_KEY.substring(1) + "\"]",
                scanKey + "\"09" + SPEND_PUBLIC_KEY.substring(2) + "\"]",
                "[" + keys + ",\"800000-\"]",
                "[" + keys + ",\"800000-tip\"]",
                "[" + keys + ",0,\"x\"]",
                "[" + keys + ",0,[],1]",
                "[\"" + SCAN_PRIVATE_KEY + "\"]");
        List<String> invalidRequests = List.of(
                silentPaymentsRequest("1", "[" + keys + "]").replace("\"jsonrpc\":\"2.0\",", ""),
                silentPaymentsRequest("1", "[" + keys + "]").replace("2.0", "1.0"),
                silentPaymentsRequest("{}", "[" + keys + "]"),
                silentPaymentsRequest("1", "\"" + SCAN_PRIVATE_KEY + "\""));

        Logger root = (Logger)LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        Level level = root.getLevel();
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        root.addAppender(appender);
        //as with the command line argument, which must not reenable the JSON-RPC server's logging
        root.setLevel(Level.DEBUG);
        try {
            for(int i = 0; i < invalidParams.size(); i++) {
                client.sendRaw(silentPaymentsRequest(String.valueOf(100 + i), invalidParams.get(i)));
                assertEquals(-32602, client.awaitResponse(100 + i).path("error").path("code").asInt(), invalidParams.get(i));
            }
            invalidRequests.forEach(client::sendRaw);
            //requests are handled in order, so all have been handled once this is answered
            client.request("server.ping");
        } finally {
            root.setLevel(level);
            root.detachAppender(appender);
        }

        for(ILoggingEvent event : List.copyOf(appender.list)) {
            assertFalse(event.getFormattedMessage().contains(SCAN_PRIVATE_KEY), event.getFormattedMessage());
            for(IThrowableProxy t = event.getThrowableProxy(); t != null; t = t.getCause()) {
                assertFalse(String.valueOf(t.getMessage()).contains(SCAN_PRIVATE_KEY), t.getMessage());
            }
        }
    }

    @Test
    public void statusQueuedBeforeUnsubscribeIsNotDelivered() throws Exception {
        connect(false, 4096);
        String scriptHash = "a0".repeat(32);
        client.request("blockchain.scripthash.subscribe", scriptHash);
        SilentPaymentScanAddress address = subscribeSilentPayments(true);

        //stall the session's writer, then change the status so it queues behind the blocked write
        stallClient(address);
        backend.setStatus(scriptHash, "01".repeat(32), true);
        Thread.sleep(200);

        //the status is queued behind the blocked write when the client unsubscribes
        int unsubscribeId = client.send("blockchain.scripthash.unsubscribe", scriptHash);
        await(() -> backend.getSubscribedConnections(scriptHash).isEmpty(), "unsubscribe to reach the backend");
        client.resumeReading();

        assertTrue(client.awaitResponse(unsubscribeId).path("result").asBoolean());
        for(int i = 0; i < 2; i++) {
            JsonNode notification = client.pollNotification(10, TimeUnit.SECONDS);
            assertEquals("blockchain.silentpayments.subscribe", notification.path("method").asText());
        }
        assertNull(client.pollNotification(300, TimeUnit.MILLISECONDS));
    }

    @Test
    public void slowClientIsDisconnected() throws Exception {
        assertSlowClientDisconnected(false);
    }

    @Test
    public void slowClientIsDisconnectedOverTls() throws Exception {
        //an SSL socket's graceful close waits without limit for the blocked writer's lock, so this hangs without an abortive close
        assertSlowClientDisconnected(true);
    }

    @Test
    public void shutdownCallsReturnEvenWhenClosingTheClientHangs() throws Exception {
        //a close that blocks, as an SSL close sending close_notify can behind a blocked write or to a client that has stopped reading
        java.util.concurrent.CountDownLatch releaseClose = new java.util.concurrent.CountDownLatch(1);
        listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress()) {
            @Override
            public Socket accept() throws IOException {
                Socket socket = new Socket() {
                    @Override
                    public synchronized void close() throws IOException {
                        try {
                            releaseClose.await();
                        } catch(InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        super.close();
                    }
                };
                implAccept(socket);
                return socket;
            }
        };
        client = new TestElectrumClient(new Socket(), listener.getLocalPort(), 0);
        Socket serverSide = listener.accept();
        ConnectionGate gate = new ConnectionGate(10, 10, Long.MAX_VALUE, Integer.MAX_VALUE, List.of());
        handler = new RequestHandler(serverSide, null, indexQuerier, gate, gate.keyFor(serverSide.getInetAddress()),
                com.sparrowwallet.frigate.io.BackendTls.trustAll());
        handlerThread = Thread.ofVirtual().name("TestRequestHandler").start(handler);
        client.request("server.version", "TestWallet", "1.4");

        //the shutdown thread is not held up by the hanging close of an idle session, nor by a forced close
        assertTimeoutPreemptively(Duration.ofSeconds(2), () -> handler.beginShutdown());
        assertTimeoutPreemptively(Duration.ofSeconds(2), () -> handler.forceClose());

        releaseClose.countDown();
        assertTrue(handlerThread.join(Duration.ofSeconds(5)));
        assertFalse(handler.isConnected());
    }

    /** Records history scans instead of querying an index. */
    private static class RecordingIndexQuerier extends com.sparrowwallet.frigate.index.IndexQuerier {
        private final List<Scan> scans = new java.util.concurrent.CopyOnWriteArrayList<>();
        private final AtomicInteger blocksScans = new AtomicInteger();
        private final AtomicInteger mempoolScans = new AtomicInteger();
        private final AtomicInteger sessionsClosed = new AtomicInteger();

        RecordingIndexQuerier() {
            super(null, null);
        }

        @Override
        public void startHistoryScan(SilentPaymentScanAddress scanAddress, Integer startHeight, Integer endHeight, SilentPaymentAddressSubscription subscription,
                                     java.lang.ref.WeakReference<com.sparrowwallet.frigate.SubscriptionStatus> subscriptionStatusRef) {
            scans.add(new Scan(startHeight, subscription));
        }

        @Override
        public void startBlocksScan(SilentPaymentScanAddress scanAddress, SilentPaymentAddressSubscription subscription,
                                    java.lang.ref.WeakReference<com.sparrowwallet.frigate.SubscriptionStatus> subscriptionStatusRef) {
            blocksScans.incrementAndGet();
        }

        @Override
        public void startMempoolScan(SilentPaymentScanAddress scanAddress, SilentPaymentAddressSubscription subscription,
                                     java.lang.ref.WeakReference<com.sparrowwallet.frigate.SubscriptionStatus> subscriptionStatusRef) {
            mempoolScans.incrementAndGet();
        }

        @Override
        public void sessionClosed(com.sparrowwallet.frigate.SubscriptionStatus subscriptionStatus) {
            //a session's waiting scans are only dropped once it is disconnected
            assertFalse(subscriptionStatus.isConnected());
            sessionsClosed.incrementAndGet();
        }

        record Scan(Integer startHeight, SilentPaymentAddressSubscription subscription) {}
    }

    private void assertSlowClientDisconnected(boolean ssl) throws Exception {
        connect(ssl, 4096);
        SilentPaymentScanAddress address = subscribeSilentPayments(true);

        //stall the writer, then overflow the notification queue behind it
        stallClient(address);
        //one more than the configured queue size
        for(int i = 0; i <= NOTIFICATION_QUEUE_SIZE; i++) {
            handler.notifySilentPayments(silentPaymentsNotification(address, 1));
        }

        //the session tears itself down: the request thread ends and the client sees the connection closed
        assertTrue(handlerThread.join(Duration.ofSeconds(10)), "session did not end after overflow");
        assertFalse(handler.isConnected());
        await(() -> backend.getOpenConnections().isEmpty(), "backend connection to close with the session");
        client.resumeReading();
        assertTrue(client.awaitDisconnect(10, TimeUnit.SECONDS));
    }
}
