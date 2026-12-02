package com.harshkataria.minidb;

import com.harshkataria.minidb.catalog.Catalog;
import com.harshkataria.minidb.catalog.IndexInfo;
import com.harshkataria.minidb.catalog.TableInfo;
import com.harshkataria.minidb.exec.Table;
import com.harshkataria.minidb.sql.Ast;
import com.harshkataria.minidb.storage.BufferPool;
import com.harshkataria.minidb.tx.LogManager;
import com.harshkataria.minidb.tx.Recovery;
import com.harshkataria.minidb.tx.Transaction;
import com.harshkataria.minidb.tx.UndoTarget;
import com.harshkataria.minidb.types.Column;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;

/**
 * An embedded relational database stored in a directory.
 *
 * <p>Concurrency model: statements and transactions are serialised by a single gate, which gives
 * serializable isolation (one transaction at a time) at the cost of no write concurrency. Durability
 * comes from the write-ahead log, fsynced at commit; crash recovery runs automatically on open.
 *
 * <pre>
 * try (Database db = Database.open(Path.of("mydb"))) {
 *     Session s = db.session();
 *     s.execute("CREATE TABLE t (id INT PRIMARY KEY, name VARCHAR(50))");
 *     s.execute("INSERT INTO t VALUES (1, 'ada')");
 *     QueryResult r = s.execute("SELECT * FROM t");
 * }
 * </pre>
 */
public final class Database implements AutoCloseable {
    private static final Pattern NAME = Pattern.compile("[a-z_][a-z0-9_]{0,63}");

    private final Path dir;
    private final Options options;
    private final BufferPool pool;
    private final LogManager log;
    private final Catalog catalog;
    private final Map<String, Table> tables = new TreeMap<>();
    private final Semaphore gate = new Semaphore(1, true);
    private final AtomicLong txnSeq = new AtomicLong();
    private final FileChannel lockChannel;
    private final FileLock fileLock;
    private Recovery.Report recoveryReport;
    private boolean closed;

    public static Database open(Path dir) {
        return new Database(dir, Options.defaults());
    }

    public static Database open(Path dir, Options options) {
        return new Database(dir, options);
    }

    private Database(Path dir, Options options) {
        this.dir = dir;
        this.options = options;
        try {
            Files.createDirectories(dir);
            lockChannel = FileChannel.open(dir.resolve("minidb.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            FileLock l;
            try {
                l = lockChannel.tryLock();
            } catch (OverlappingFileLockException e) {
                l = null;
            }
            if (l == null) {
                lockChannel.close();
                throw new SqlException("Database " + dir + " is already open in another process or session");
            }
            fileLock = l;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        this.catalog = new Catalog(dir.resolve("catalog.meta"));
        this.pool = new BufferPool(options.bufferPoolPages());
        this.log = new LogManager(dir.resolve("wal.log"), options.syncOnCommit());
        pool.setBeforeWrite(log::flush);
        for (TableInfo info : catalog.tables().values()) {
            tables.put(info.name(), new Table(pool, dir, info));
        }
        if (log.hasRecords()) {
            recoveryReport = Recovery.run(log.readAll(), name -> {
                Table t = tables.get(name);
                return t == null ? null : t.heap();
            });
            pool.flushAll();
            for (Table t : tables.values()) t.openIndexes(true);
            pool.flushAll();
            log.truncate();
        } else {
            for (Table t : tables.values()) t.openIndexes(false);
        }
    }

    // ------------------------------------------------------------------ public API

    public Session session() {
        return new Session(this);
    }

    /** Convenience: run one statement in autocommit mode on a fresh session. */
    public QueryResult execute(String sql) {
        return session().execute(sql);
    }

    public Path directory() { return dir; }
    public Options options() { return options; }
    public BufferPool bufferPool() { return pool; }

    /** Non-null if the last open had to recover from an unclean shutdown. */
    public Recovery.Report recoveryReport() { return recoveryReport; }

    public Table table(String name) {
        Table t = tables.get(name);
        if (t == null) throw new SqlException("Unknown table: " + name);
        return t;
    }

    public Map<String, Table> tables() { return tables; }

    public boolean isOpen() { return !closed; }

    // ------------------------------------------------------------------ gate and transactions (used by Session)

    void acquire() {
        try {
            if (!gate.tryAcquire(30, TimeUnit.SECONDS)) {
                throw new SqlException("Database is busy: another transaction is holding the lock");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new SqlException("Interrupted while waiting for the database lock");
        }
        if (closed) {
            gate.release();
            throw new SqlException("Database is closed");
        }
    }

    void release() {
        gate.release();
    }

    Transaction newTransaction() {
        return new Transaction(txnSeq.incrementAndGet(), log, name -> {
            Table t = tables.get(name);
            return t == null ? null : (UndoTarget) t;
        });
    }

    /** Checkpoints when the log has grown large. Call only while holding the gate with no active transaction. */
    void maybeCheckpoint() {
        if (log.sizeBytes() > options.checkpointLogBytes()) checkpoint();
    }

    /** Flushes every dirty page and empties the log. Requires that no transaction is active. */
    void checkpoint() {
        pool.flushAll();
        log.truncate();
    }

    // ------------------------------------------------------------------ DDL

    private static String validName(String n) {
        if (!NAME.matcher(n).matches()) throw new SqlException("Invalid name \"" + n + "\": use letters, digits and underscores");
        return n;
    }

    String createTable(Ast.CreateTable ct) {
        String name = validName(ct.name());
        if (tables.containsKey(name)) {
            if (ct.ifNotExists()) return "Table " + name + " already exists, skipped";
            throw new SqlException("Table already exists: " + name);
        }
        Set<String> seen = new HashSet<>();
        for (Column c : ct.columns()) {
            validName(c.name());
            if (!seen.add(c.name())) throw new SqlException("Duplicate column name: " + c.name());
        }
        TableInfo info = new TableInfo(name, ct.columns());
        for (Column c : ct.columns()) {
            if (c.primaryKey()) info.indexes().add(new IndexInfo("pk_" + name, name, c.name(), true));
        }
        for (String u : ct.uniqueColumns()) {
            if (info.columnIndex(u) < 0) throw new SqlException("UNIQUE column not found: " + u);
            boolean already = info.indexes().stream().anyMatch(i -> i.column().equals(u));
            if (!already) info.indexes().add(new IndexInfo("uq_" + name + "_" + u, name, u, true));
        }
        Table t = new Table(pool, dir, info);
        t.openIndexes(false);
        tables.put(name, t);
        catalog.tables().put(name, info);
        catalog.save();
        checkpoint();
        return "CREATE TABLE";
    }

    String dropTable(Ast.DropTable dt) {
        Table t = tables.get(dt.name());
        if (t == null) {
            if (dt.ifExists()) return "Table " + dt.name() + " does not exist, skipped";
            throw new SqlException("Unknown table: " + dt.name());
        }
        checkpoint();
        tables.remove(dt.name());
        catalog.tables().remove(dt.name());
        catalog.save();
        t.destroy();
        return "DROP TABLE";
    }

    String createIndex(Ast.CreateIndex ci) {
        Table t = table(ci.table());
        String name = validName(ci.name());
        if (name.startsWith("pk_") || name.startsWith("uq_")) {
            throw new SqlException("Index names starting with pk_ or uq_ are reserved for constraints");
        }
        if (catalog.findIndex(name) != null) throw new SqlException("Index already exists: " + name);
        int col = t.info().columnIndex(ci.column());
        if (col < 0) throw new SqlException("Unknown column: " + ci.table() + "." + ci.column());
        ensureNotIndexed(t, ci.column());
        IndexInfo ii = new IndexInfo(name, ci.table(), ci.column(), ci.unique());
        t.createIndex(ii);
        t.info().indexes().add(ii);
        catalog.save();
        checkpoint();
        return "CREATE INDEX";
    }

    private static void ensureNotIndexed(Table t, String column) {
        for (IndexInfo i : t.info().indexes()) {
            if (i.column().equals(column)) throw new SqlException("Column " + column + " is already indexed by " + i.name());
        }
    }

    String dropIndex(Ast.DropIndex di) {
        IndexInfo ii = catalog.findIndex(di.name());
        if (ii == null) throw new SqlException("Unknown index: " + di.name());
        if (ii.name().startsWith("pk_") || ii.name().startsWith("uq_")) {
            throw new SqlException("Cannot drop constraint index " + ii.name());
        }
        Table t = table(ii.table());
        t.dropIndex(ii.name());
        t.info().indexes().remove(ii);
        catalog.save();
        checkpoint();
        return "DROP INDEX";
    }

    // ------------------------------------------------------------------ lifecycle

    @Override
    public void close() {
        if (closed) return;
        try {
            if (!gate.tryAcquire(5, TimeUnit.SECONDS)) {
                // An open transaction would be lost on shutdown; recovery will roll it back on the next open.
                throw new SqlException("Cannot close: a transaction is still active");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        closed = true;
        try {
            checkpoint();
            for (Table t : new ArrayList<>(tables.values())) t.close();
            log.close();
            releaseFileLock();
        } finally {
            gate.release();
        }
    }

    /**
     * Test hook: abruptly stops the engine without a checkpoint, like a power failure.
     *
     * @param flushPages if true, dirty data pages are written first (so uncommitted changes reach disk,
     *                   exercising undo); if false, nothing but the already-flushed log survives (exercising redo)
     */
    public void simulateCrash(boolean flushPages) {
        if (closed) return;
        closed = true;
        if (flushPages) pool.flushAll();
        log.abandon();
        pool.discardAll();
        releaseFileLock();
    }

    private void releaseFileLock() {
        try {
            fileLock.release();
            lockChannel.close();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
