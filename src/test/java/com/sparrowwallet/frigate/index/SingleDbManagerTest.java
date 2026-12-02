package com.sparrowwallet.frigate.index;

import com.sparrowwallet.frigate.Frigate;
import com.sparrowwallet.frigate.TestFrigateHome;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.SQLException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

public class SingleDbManagerTest {
    @TempDir
    Path tempDir;

    @BeforeEach
    public void setUp() {
        //reads open the database read-only and load the scanning extension, extracted under Frigate's home
        System.setProperty(Frigate.APP_HOME_PROPERTY, TestFrigateHome.get().toString());
    }

    /**
     * @return a manager for a new database file, created by a first write as the index does, since reads open it read-only
     */
    private SingleDbManager newDbManager() throws Exception {
        SingleDbManager dbManager = new SingleDbManager(DbManager.DB_PREFIX + tempDir.resolve("test.duckdb"));
        dbManager.executeWrite(conn -> null);
        return dbManager;
    }

    //regression for the three-way DB deadlock: once a writer holds the writerWaiting permit, any new executeRead parks in wait().
    //The implicit close() in try-with-resources does shutdown+awaitTermination, which doesn't interrupt - shutdownNow is the load-bearing call.
    @Test
    public void testShutdownNowInterruptsExecuteReadParkedBehindWriter() throws Exception {
        SingleDbManager dbManager = new SingleDbManager(DbManager.DB_PREFIX);
        CountDownLatch writerHoldingPermit = new CountDownLatch(1);
        CountDownLatch writerMayRelease = new CountDownLatch(1);

        //writer takes the writerWaiting permit + write lock and holds them until the test releases it
        Thread writer = new Thread(() -> {
            try {
                dbManager.executeWrite(conn -> {
                    writerHoldingPermit.countDown();
                    try {
                        writerMayRelease.await();
                    } catch(InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    return null;
                });
            } catch(Exception ignored) {
            }
        }, "deadlock-test-writer");

        try {
            writer.start();
            writerHoldingPermit.await();

            //schedule a task that will park in SingleDbManager.executeRead.wait() (writerWaiting.availablePermits()==0)
            ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(1);
            executor.scheduleAtFixedRate(() -> {
                try {
                    dbManager.executeRead(conn -> null);
                } catch(Exception ignored) {
                }
            }, 0, 100, TimeUnit.MILLISECONDS);

            //give the task time to fire and park
            Thread.sleep(200);

            //the load-bearing claim of the fix: shutdownNow interrupts the parked executeRead so the executor terminates promptly
            executor.shutdownNow();
            boolean terminated = executor.awaitTermination(2, TimeUnit.SECONDS);

            assertTrue(terminated, "shutdownNow should interrupt the parked executeRead and let the executor terminate");
        } finally {
            writerMayRelease.countDown();
            writer.join(2000);
            dbManager.close();
        }
    }

    //a reader switching from write mode used to wait, while holding the read lock, for a writer that was itself waiting for that lock
    @Test
    public void readsAndWritesAlternatingDoNotDeadlock() throws Exception {
        SingleDbManager dbManager = newDbManager();
        AtomicLong reads = new AtomicLong();
        AtomicLong writes = new AtomicLong();
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(500);
        Thread reader = Thread.ofPlatform().daemon().start(() -> loop(deadline, reads, () -> dbManager.executeRead(conn -> null)));
        Thread writer = Thread.ofPlatform().daemon().start(() -> loop(deadline, writes, () -> dbManager.executeWrite(conn -> null)));
        try {
            reader.join(5000);
            writer.join(5000);
            assertFalse(reader.isAlive() || writer.isAlive(), "deadlocked after " + reads + " reads and " + writes + " writes");
            assertTrue(reads.get() > 0 && writes.get() > 0);
        } finally {
            dbManager.close(1, TimeUnit.SECONDS);
        }
    }

    @Test
    public void closeWaitsForReadInProgressAndRefusesLaterOperations() throws Exception {
        SingleDbManager dbManager = newDbManager();
        CountDownLatch reading = new CountDownLatch(1);
        CountDownLatch mayFinish = new CountDownLatch(1);
        AtomicReference<Object> readResult = new AtomicReference<>();
        Thread reader = Thread.ofPlatform().daemon().start(() -> {
            try {
                readResult.set(dbManager.executeRead(conn -> {
                    reading.countDown();
                    await(mayFinish);
                    return conn.isClosed() ? "closed" : "open";
                }));
            } catch(Exception e) {
                readResult.set(e);
            }
        });
        assertTrue(reading.await(5, TimeUnit.SECONDS), "the read did not start: " + readResult.get());

        Thread closer = Thread.ofPlatform().daemon().start(() -> dbManager.close(5, TimeUnit.SECONDS));
        Thread.sleep(200);
        assertTrue(closer.isAlive(), "close returned while a read was in progress");

        mayFinish.countDown();
        reader.join(2000);
        closer.join(2000);
        assertFalse(closer.isAlive());
        assertEquals("open", readResult.get());
        assertThrows(SQLException.class, () -> dbManager.executeRead(conn -> null));
        assertThrows(SQLException.class, () -> dbManager.executeWrite(conn -> null));
        assertFalse(dbManager.isReadPoolActive());
    }

    @FunctionalInterface
    private interface DbOperation {
        void run() throws Exception;
    }

    private static void loop(long deadline, AtomicLong count, DbOperation operation) {
        try {
            while(System.nanoTime() < deadline) {
                operation.run();
                count.incrementAndGet();
            }
        } catch(Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch(InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
