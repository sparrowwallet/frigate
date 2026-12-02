package com.sparrowwallet.frigate.bitcoind;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.common.eventbus.Subscribe;
import com.sparrowwallet.drongo.protocol.Sha256Hash;
import com.sparrowwallet.drongo.wallet.BlockTransaction;
import com.sparrowwallet.frigate.Frigate;
import com.sparrowwallet.frigate.TestFrigateHome;
import com.sparrowwallet.frigate.index.Index;
import com.sparrowwallet.frigate.io.Config;
import com.sparrowwallet.frigate.io.Server;
import com.sparrowwallet.frigate.io.Storage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Indexes blocks from a fake Bitcoin Core through BitcoindClient's polling, shortened to every 100ms, to check that a failure part-way
 * through indexing never leaves a block out of the index.
 */
public class BlockIndexingTest {
    private static final int ALT_CHAIN = 0x900000;
    private static final int MAIN_CHAIN = 0x1000;
    private static final int SECOND_ALT_CHAIN = 0xA00000;
    private static final long POLL_PERIOD_MS = 100;

    @TempDir
    Path tempDir;

    private String previousHome;
    private final FakeBitcoind bitcoind = new FakeBitcoind();
    private final List<Object> reorgEvents = new CopyOnWriteArrayList<>();
    private Index blocksIndex;
    private Index mempoolIndex;
    private BitcoindClient client;

    @BeforeEach
    public void setUp() {
        previousHome = System.getProperty(Frigate.APP_HOME_PROPERTY);
        System.setProperty(Frigate.APP_HOME_PROPERTY, TestFrigateHome.get().toString());
        Config config = new Config();
        config.getDatabase().setUrl("jdbc:duckdb:" + tempDir.resolve("frigate.duckdb"));
        Config.setInstance(config);
        //the recent block hashes are kept in the shared home directory, and belong to another test's chain
        new File(Storage.getFrigateDir(), "recentblocks").delete();
        Frigate.getEventBus().register(this);
    }

    @AfterEach
    public void tearDown() {
        if(client != null) {
            client.stop();
        }
        if(blocksIndex != null) {
            blocksIndex.close();
        }
        if(mempoolIndex != null) {
            mempoolIndex.close();
        }
        Frigate.getEventBus().unregister(this);
        Config.setInstance(null);
        if(previousHome == null) {
            System.clearProperty(Frigate.APP_HOME_PROPERTY);
        } else {
            System.setProperty(Frigate.APP_HOME_PROPERTY, previousHome);
        }
    }

    @Subscribe
    public void reorgStart(BlockReorgSyncStart event) {
        reorgEvents.add(event);
    }

    @Subscribe
    public void reorgComplete(BlockReorgSyncComplete event) {
        reorgEvents.add(event);
    }

    private void start(Index index) {
        blocksIndex = index;
        mempoolIndex = new Index(0, true, 1000);
        client = new BitcoindClient(blocksIndex, mempoolIndex, bitcoind, POLL_PERIOD_MS);
        client.initialize();
    }

    @Test
    public void blockThatFailedToFetchIsIndexedByTheNextPoll() throws Exception {
        start(new Index(1, false, 1000));
        assertEquals(3, blocksIndex.getLastBlockIndexed());

        bitcoind.failGetBlock.put(4, 1);
        bitcoind.tipHeight = 4;

        await(() -> blocksIndex.getLastBlockIndexed() == 4);
        assertEquals(List.of(1, 2, 3, 4), bitcoind.blocksServed);
        assertArrayEquals(hashBytes(4, MAIN_CHAIN), blocksIndex.getLastBlockHash());
        //the failed poll is not mistaken for a reorg
        assertEquals(List.of(), reorgEvents);
    }

    @Test
    public void blockThatFailedToWriteIsIndexedByTheNextPoll() throws Exception {
        FailingIndex index = new FailingIndex(5);
        start(index);
        bitcoind.tipHeight = 6;

        await(() -> blocksIndex.getLastBlockIndexed() == 6);
        //indexing stopped at the failed block rather than carrying on past it, and retried it
        assertEquals(2, index.attempts.get());
        assertEquals(List.of(1, 2, 3, 4, 5, 6), index.written);
        assertEquals(List.of(), reorgEvents);
    }

    @Test
    public void reorgIsDetectedAtTheLastBlockWritten() throws Exception {
        start(new Index(1, false, 1000));
        bitcoind.tipHeight = 4;
        await(() -> blocksIndex.getLastBlockIndexed() == 4);

        //blocks from height 4 are replaced, and block 5 is added on top
        bitcoind.forkHeight = 4;
        bitcoind.tipHeight = 5;

        await(() -> blocksIndex.getLastBlockIndexed() == 5 && reorgEvents.size() == 2);
        assertArrayEquals(hashBytes(5, ALT_CHAIN), blocksIndex.getLastBlockHash());
        assertEquals(List.of(new BlockReorgSyncStart(3), new BlockReorgSyncComplete(3)), reorgEvents);
        assertEquals(List.of(1, 2, 3, 4, 4, 5), bitcoind.blocksServed);
    }

    @Test
    public void reorgCompletesWhenReindexingFails() throws Exception {
        start(new Index(1, false, 1000));
        bitcoind.forkHeight = 3;
        bitcoind.failGetBlock.put(3, 1);
        bitcoind.tipHeight = 4;

        //the replacement block fails to fetch, but subscriptions are still released from waiting for the rescan, and a later poll indexes it
        await(() -> blocksIndex.getLastBlockIndexed() == 4);
        assertEquals(List.of(new BlockReorgSyncStart(2), new BlockReorgSyncComplete(2)), reorgEvents);
        assertArrayEquals(hashBytes(4, ALT_CHAIN), blocksIndex.getLastBlockHash());
    }

    @Test
    public void reorgWhileIndexingIsDetected() throws Exception {
        bitcoind.tipHeight = 2;
        start(new Index(1, false, 1000));

        //block 3 is replaced just after it is fetched from the old chain, so block 4 comes from the new chain and does not follow it
        bitcoind.afterGetBlock = height -> {
            if(height == 3 && bitcoind.forkHeight == Integer.MAX_VALUE) {
                bitcoind.forkHeight = 3;
            }
        };
        bitcoind.tipHeight = 4;

        await(() -> blocksIndex.getLastBlockIndexed() == 4 && reorgEvents.size() == 2);
        assertEquals(List.of(new BlockReorgSyncStart(2), new BlockReorgSyncComplete(2)), reorgEvents);
        assertArrayEquals(hashBytes(4, ALT_CHAIN), blocksIndex.getLastBlockHash());
        assertTrue(bitcoind.hashesServed.contains(hash(3, ALT_CHAIN)), "the replaced block 3 was re-indexed");
    }

    @Test
    public void reorgReplacingTheBlockAReorgStartedFromIsDetected() throws Exception {
        start(new Index(1, false, 1000));
        bitcoind.tipHeight = 4;
        await(() -> blocksIndex.getLastBlockIndexed() == 4);

        //block 4 is replaced, and re-indexing it keeps failing, leaving the marker at block 3
        bitcoind.failGetBlock.put(4, Integer.MAX_VALUE);
        bitcoind.forkHeight = 4;
        await(() -> reorgEvents.size() == 2);
        assertEquals(3, blocksIndex.getLastBlockIndexed());

        //before a later poll indexes block 4, a second reorg replaces block 3 as well
        bitcoind.secondForkHeight = 3;
        bitcoind.failGetBlock.put(4, 0);

        await(() -> reorgEvents.size() == 4 && blocksIndex.getLastBlockIndexed() == 4);
        assertEquals(List.of(new BlockReorgSyncStart(3), new BlockReorgSyncComplete(3), new BlockReorgSyncStart(2), new BlockReorgSyncComplete(2)), reorgEvents);
        assertArrayEquals(hashBytes(4, SECOND_ALT_CHAIN), blocksIndex.getLastBlockHash());
        assertTrue(bitcoind.hashesServed.contains(hash(3, SECOND_ALT_CHAIN)), "the replaced block 3 was re-indexed");
    }

    @Test
    public void reorgWhileStoppedIsRolledBackAfterInitialBlockDownload() throws Exception {
        start(new Index(1, false, 1000));
        client.stop();
        blocksIndex.close();
        mempoolIndex.close();

        //while stopped, block 3 is replaced and block 4 added, and on restart Bitcoin Core is catching up, so initialize() waits for it to finish
        bitcoind.forkHeight = 3;
        bitcoind.tipHeight = 4;
        bitcoind.initialBlockDownload = true;
        blocksIndex = new Index(1, false, 1000);
        mempoolIndex = new Index(0, true, 1000);
        client = new BitcoindClient(blocksIndex, mempoolIndex, bitcoind, POLL_PERIOD_MS);
        Thread initializer = Thread.ofVirtual().unstarted(client::initialize);
        //the poll that sees the download end then gets ahead of initialize(), as it often does against a real node
        bitcoind.slowThread = initializer;
        initializer.start();
        Thread.sleep(300);
        bitcoind.initialBlockDownload = false;
        initializer.join(TimeUnit.SECONDS.toMillis(20));

        //the startup check rolls back the replaced block rather than the poll indexing on top of it
        assertTrue(bitcoind.hashesServed.contains(hash(3, ALT_CHAIN)), "the replaced block 3 was re-indexed");
        assertArrayEquals(hashBytes(4, ALT_CHAIN), blocksIndex.getLastBlockHash());
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while(!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(100);
        }
        assertTrue(condition.getAsBoolean());
    }

    private static String hash(int height, int chain) {
        return String.format("%064x", height + chain);
    }

    private static byte[] hashBytes(int height, int chain) {
        return Sha256Hash.wrap(hash(height, chain)).getBytes();
    }

    /** Fails the write of one block once. */
    private static class FailingIndex extends Index {
        private final int failHeight;
        private final AtomicInteger attempts = new AtomicInteger();
        private final List<Integer> written = new CopyOnWriteArrayList<>();

        FailingIndex(int failHeight) {
            super(1, false, 1000);
            this.failHeight = failHeight;
        }

        @Override
        public void addToIndex(int height, byte[] blockHash, Map<BlockTransaction, byte[]> transactions) {
            if(height == failHeight && attempts.getAndIncrement() == 0) {
                throw new IllegalStateException("Error adding to index");
            }
            super.addToIndex(height, blockHash, transactions);
            if(height > 0) {
                written.add(height);
            }
        }
    }

    /** A chain of empty blocks, which can fork from a height onto an alternative chain and from another onto a second, and whose getblock can fail for a height. */
    private class FakeBitcoind extends BitcoindTransport {
        private final ObjectMapper mapper = new ObjectMapper();
        private volatile int tipHeight = 3;
        private volatile int forkHeight = Integer.MAX_VALUE;
        private volatile int secondForkHeight = Integer.MAX_VALUE;
        private volatile boolean initialBlockDownload;
        private volatile Thread slowThread;
        private volatile java.util.function.IntConsumer afterGetBlock = height -> {};
        private final Map<Integer, Integer> failGetBlock = new java.util.concurrent.ConcurrentHashMap<>();
        private final List<Integer> blocksServed = new CopyOnWriteArrayList<>();
        private final List<String> hashesServed = new CopyOnWriteArrayList<>();

        FakeBitcoind() {
            super(new Server("http://127.0.0.1:1"), "user:pass");
        }

        private String hashAt(int height) {
            return hash(height, height >= secondForkHeight ? SECOND_ALT_CHAIN : height >= forkHeight ? ALT_CHAIN : MAIN_CHAIN);
        }

        private int heightOf(String hash) {
            int value = Integer.parseInt(hash, 16);
            return value >= SECOND_ALT_CHAIN ? value - SECOND_ALT_CHAIN : value >= ALT_CHAIN ? value - ALT_CHAIN : value - MAIN_CHAIN;
        }

        @Override
        public String pass(String request) throws IOException {
            if(Thread.currentThread() == slowThread) {
                try {
                    Thread.sleep(50);
                } catch(InterruptedException e) {
                    throw new IOException(e);
                }
            }
            JsonNode node = mapper.readTree(request);
            String method = node.get("method").asText();
            JsonNode params = node.get("params");
            String id = node.get("id").toString();
            String result = switch(method) {
                case "getnetworkinfo" -> "{\"version\":290000,\"subversion\":\"test\",\"networkactive\":true}";
                case "getblockchaininfo" -> "{\"blocks\":" + tipHeight + ",\"headers\":" + tipHeight + ",\"bestblockhash\":\"" + hashAt(tipHeight)
                        + "\",\"initialblockdownload\":" + initialBlockDownload + ",\"time\":1,\"verificationprogress\":1.0,\"pruned\":false}";
                case "getblockheader" -> {
                    int height = heightOf(params.get(0).asText());
                    yield "{\"hash\":\"" + hashAt(height) + "\",\"confirmations\":1,\"height\":" + height + ",\"version\":1,\"versionHex\":\"00000001\",\"merkleroot\":\""
                            + hash(0, MAIN_CHAIN) + "\",\"time\":1,\"mediantime\":1,\"nonce\":0,\"bits\":\"1d00ffff\",\"difficulty\":1.0,\"chainwork\":\"00\",\"nTx\":0,"
                            + "\"previousblockhash\":\"" + hashAt(height - 1) + "\"}";
                }
                case "getblockhash" -> "\"" + hashAt(params.get(0).asInt()) + "\"";
                case "getblock" -> {
                    int height = heightOf(params.get(0).asText());
                    if(failGetBlock.merge(height, -1, Integer::sum) >= 0) {
                        yield null;
                    }
                    blocksServed.add(height);
                    afterGetBlock.accept(height);
                    hashesServed.add(params.get(0).asText());
                    yield "{\"hash\":\"" + params.get(0).asText() + "\",\"height\":" + height + ",\"time\":1,\"previousblockhash\":\"" + hashAt(height - 1) + "\",\"tx\":[]}";
                }
                case "getrawmempool", "getzmqnotifications" -> "[]";
                default -> throw new IOException("Unexpected method " + method);
            };
            if(result == null) {
                return "{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"error\":{\"code\":-1,\"message\":\"simulated failure\"}}";
            }
            return "{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"result\":" + result + "}";
        }
    }
}
