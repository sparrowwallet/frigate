package com.sparrowwallet.frigate.index;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.concurrent.Semaphore;

public class SingleDbManager extends AbstractDbManager {
    private static final Logger log = LoggerFactory.getLogger(SingleDbManager.class);

    private final String connectionUrl;
    private final ReadWriteLock rwLock;
    private final Semaphore writerWaiting;

    private Connection writeConnection;
    private DuckDBReadPool readPool;
    private boolean inWriteMode;
    private volatile boolean shutdown = false;

    public SingleDbManager(String connectionUrl) {
        super();
        this.connectionUrl = connectionUrl;
        this.rwLock = new ReentrantReadWriteLock(true);
        this.writerWaiting = new Semaphore(1);
        this.inWriteMode = false;
    }

    //Operations passed to executeRead must not await an operation that itself calls executeRead on another thread
    public <T> T executeRead(DbManager.ReadOperation<T> operation) throws SQLException, InterruptedException {
        if(shutdown) {
            throw new SQLException("Connection manager is shutting down");
        }

        if(writerWaiting.availablePermits() == 0) {
            synchronized(this) {
                while(writerWaiting.availablePermits() == 0 && !shutdown) {
                    wait();
                }
            }
        }

        rwLock.readLock().lock();
        DuckDBReadPool pool = null;
        Connection conn = null;
        try {
            //checked under the lock, as close() takes the write lock: a read queued behind it must not reopen the database
            if(shutdown) {
                throw new SQLException("Connection manager is shutting down");
            }
            pool = ensureReadMode();
            conn = pool.getConnection();
            return operation.execute(conn);
        } finally {
            if(conn != null) {
                pool.releaseConnection(conn);
            }
            rwLock.readLock().unlock();
        }
    }

    public <T> T executeWrite(DbManager.WriteOperation<T> operation) throws SQLException, InterruptedException {
        if(shutdown) {
            throw new SQLException("Connection manager is shutting down");
        }

        writerWaiting.acquire();
        try {
            rwLock.writeLock().lock();
            try {
                if(shutdown) {
                    throw new SQLException("Connection manager is shutting down");
                }
                return operation.execute(ensureWriteMode());
            } finally {
                rwLock.writeLock().unlock();
            }
        } finally {
            writerWaiting.release();
            synchronized(this) {
                notifyAll();
            }
        }
    }

    /**
     * Called with the read lock held, so no write is in progress and the write connection can be closed without waiting.
     * @return the read pool to take a connection from, and to return it to
     */
    private synchronized DuckDBReadPool ensureReadMode() throws SQLException {
        if(inWriteMode || readPool == null) {
            log.debug("Switching to READ mode");
            closeWriteConnection();
            createReadPool();
            inWriteMode = false;
        }
        return readPool;
    }

    /**
     * Called with the write lock held, so no read is in progress and the read pool can be closed.
     */
    private synchronized Connection ensureWriteMode() throws SQLException {
        if(!inWriteMode || writeConnection == null) {
            log.debug("Switching to WRITE mode");
            closeReadPool();
            createWriteConnection();
            inWriteMode = true;
        }
        return writeConnection;
    }

    private void createReadPool() {
        if(readPool != null) {
            return;
        }

        try {
            readPool = new DuckDBReadPool(connectionUrl, 10);
        } catch(SQLException e) {
            throw new RuntimeException("Failed to create DuckDB read pool", e);
        }
    }

    private void createWriteConnection() throws SQLException {
        if(writeConnection != null) {
            return;
        }

        writeConnection = createWriteConnection(connectionUrl);
    }

    private void closeWriteConnection() throws SQLException {
        if(writeConnection != null) {
            try {
                if(!writeConnection.isClosed()) {
                    writeConnection.close();
                }
            } finally {
                writeConnection = null;
                log.debug("Closed write connection");
            }
        }
    }

    private void closeReadPool() {
        if(readPool != null) {
            try {
                readPool.close();
            } finally {
                readPool = null;
                log.debug("Closed read connection pool");
            }
        }
    }

    public void close() {
        close(30, TimeUnit.SECONDS);
    }

    /**
     * Stops new operations, then waits up to the timeout for those in progress to finish before closing the connections.
     */
    public void close(long timeout, TimeUnit timeUnit) {
        log.debug("Starting graceful shutdown...");
        shutdown = true;

        //wake reads waiting for a writer, so they see the shutdown
        synchronized(this) {
            notifyAll();
        }

        boolean locked = false;
        try {
            locked = rwLock.writeLock().tryLock(timeout, timeUnit);
        } catch(InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if(!locked) {
            log.error("Timed out waiting for database operations to finish, closing anyway");
        }

        try {
            synchronized(this) {
                try {
                    closeWriteConnection();
                } catch(Exception e) {
                    log.error("Error closing write connection", e);
                }

                try {
                    closeReadPool();
                } catch(Exception e) {
                    log.error("Error closing read pool", e);
                }
            }
        } finally {
            if(locked) {
                rwLock.writeLock().unlock();
            }
        }

        log.debug("Shutdown complete");
    }

    public boolean isReadPoolActive() {
        return readPool != null;
    }

    public boolean isShutdown() {
        return shutdown;
    }

    public boolean isInWriteMode() {
        return inWriteMode;
    }
}
