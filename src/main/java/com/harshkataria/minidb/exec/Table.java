package com.harshkataria.minidb.exec;

import com.harshkataria.minidb.SqlException;
import com.harshkataria.minidb.catalog.IndexInfo;
import com.harshkataria.minidb.catalog.TableInfo;
import com.harshkataria.minidb.index.BPlusTree;
import com.harshkataria.minidb.storage.BufferPool;
import com.harshkataria.minidb.storage.HeapFile;
import com.harshkataria.minidb.storage.RecordId;
import com.harshkataria.minidb.tx.LogRecord;
import com.harshkataria.minidb.tx.Transaction;
import com.harshkataria.minidb.tx.UndoTarget;
import com.harshkataria.minidb.types.Column;
import com.harshkataria.minidb.types.RowCodec;
import com.harshkataria.minidb.types.Values;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

/**
 * A table: a heap file of rows plus its B+ Tree indexes. All row changes are write-ahead logged through
 * the supplied {@link Transaction}, keep every index in sync, and enforce NOT NULL / UNIQUE constraints.
 */
public final class Table implements UndoTarget {
    private final TableInfo info;
    private final Column[] cols;
    private final BufferPool pool;
    private final Path dir;
    private final HeapFile heap;
    private final List<TableIndex> indexes = new ArrayList<>();
    private long rowCount;
    private long modsSinceAnalyze;
    private long rowsAtAnalyze;

    public Table(BufferPool pool, Path dir, TableInfo info) {
        this.pool = pool;
        this.dir = dir;
        this.info = info;
        this.cols = info.columnArray();
        this.heap = HeapFile.open(pool, dir.resolve(info.heapFile()));
        this.rowCount = heap.countRows();
    }

    // ------------------------------------------------------------------ accessors

    public TableInfo info() { return info; }
    public String name() { return info.name(); }
    public Column[] columns() { return cols; }
    public HeapFile heap() { return heap; }
    public List<TableIndex> indexes() { return indexes; }
    public long rowCount() { return rowCount; }

    public Schema schema(String alias) {
        List<Schema.Col> out = new ArrayList<>();
        for (Column c : cols) out.add(new Schema.Col(alias, c.name(), c.type()));
        return new Schema(out);
    }

    public TableIndex indexOn(int column) {
        for (TableIndex i : indexes) if (i.column == column) return i;
        return null;
    }

    public TableIndex indexNamed(String name) {
        for (TableIndex i : indexes) if (i.info.name().equals(name)) return i;
        return null;
    }

    public Object[] decode(byte[] data) {
        return RowCodec.decode(data, cols);
    }

    public Object[] read(RecordId rid) {
        byte[] d = heap.read(rid);
        return d == null ? null : decode(d);
    }

    // ------------------------------------------------------------------ index management

    /** Opens the index files declared in the catalog, rebuilding them from the heap if requested. */
    public void openIndexes(boolean rebuild) {
        rowCount = heap.countRows();
        for (IndexInfo ii : info.indexes()) openIndex(ii, rebuild);
        analyze();
    }

    private TableIndex openIndex(IndexInfo ii, boolean rebuild) {
        Path file = dir.resolve(TableInfo.indexFile(ii.name()));
        try {
            if (rebuild) Files.deleteIfExists(file);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        int col = info.columnIndex(ii.column());
        boolean fresh = rebuild || !Files.exists(file);
        BPlusTree tree = BPlusTree.open(pool, file, cols[col].type(), 0);
        TableIndex ti = new TableIndex(ii, col, tree);
        if (fresh) {
            try {
                Iterator<HeapFile.Entry> it = heap.scan();
                while (it.hasNext()) {
                    HeapFile.Entry e = it.next();
                    Object key = decode(e.data())[col];
                    if (key == null) continue;
                    if (ii.unique() && tree.containsKey(key)) {
                        throw new SqlException("Cannot create unique index \"" + ii.name() + "\": duplicate value " + Values.format(key));
                    }
                    tree.insert(key, e.rid());
                }
            } catch (RuntimeException ex) {
                tree.close();
                try {
                    Files.deleteIfExists(file);
                } catch (IOException ignored) {
                    // best effort cleanup
                }
                throw ex;
            }
        }
        indexes.add(ti);
        ti.refreshStats();
        return ti;
    }

    /** CREATE INDEX on an existing table: builds the tree from the current heap contents. */
    public TableIndex createIndex(IndexInfo ii) {
        return openIndex(ii, true);
    }

    public void dropIndex(String name) {
        TableIndex ti = indexNamed(name);
        if (ti == null) return;
        indexes.remove(ti);
        ti.tree.close();
        try {
            Files.deleteIfExists(dir.resolve(TableInfo.indexFile(name)));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Refreshes planner statistics for the table and its indexes. */
    public void analyze() {
        rowCount = rowCount < 0 ? heap.countRows() : rowCount;
        for (TableIndex i : indexes) i.refreshStats();
        modsSinceAnalyze = 0;
        rowsAtAnalyze = rowCount;
    }

    /** Re-analyzes automatically once enough rows changed, so cost estimates track the data. */
    public void ensureFreshStats() {
        if (modsSinceAnalyze > Math.max(20, rowsAtAnalyze / 5)) analyze();
    }

    // ------------------------------------------------------------------ validation

    /** Coerces values to column types and enforces NOT NULL and VARCHAR length. */
    public Object[] prepare(Object[] row) {
        if (row.length != cols.length) throw new SqlException("Expected " + cols.length + " values but got " + row.length);
        Object[] out = new Object[cols.length];
        for (int i = 0; i < cols.length; i++) {
            Column c = cols[i];
            Object v = Values.coerce(row[i], c.type());
            if (v == null && c.notNull()) throw new SqlException("Column \"" + c.name() + "\" cannot be NULL");
            if (v instanceof String s && s.length() > c.length()) {
                throw new SqlException("Value too long for " + c.name() + " " + c.typeName() + " (" + s.length() + " characters)");
            }
            out[i] = v;
        }
        return out;
    }

    private void checkUnique(Object[] row, Object[] old) {
        for (TableIndex ti : indexes) {
            if (!ti.info.unique()) continue;
            Object key = row[ti.column];
            if (key == null) continue;
            if (old != null && old[ti.column] != null && Values.compare(old[ti.column], key) == 0) continue;
            if (ti.tree.containsKey(key)) {
                throw new SqlException("Duplicate key value violates unique constraint \"" + ti.info.name()
                        + "\": " + ti.info.column() + " = " + Values.format(key));
            }
        }
    }

    // ------------------------------------------------------------------ DML (logged)

    public RecordId insert(Transaction tx, Object[] rawRow) {
        Object[] row = prepare(rawRow);
        checkUnique(row, null);
        return insertPrepared(tx, row);
    }

    private RecordId insertPrepared(Transaction tx, Object[] row) {
        byte[] bytes = RowCodec.encode(row, cols);
        RecordId rid = heap.insert(bytes, r -> tx.log(LogRecord.insert(tx.id(), name(), r, bytes)));
        for (TableIndex ti : indexes) {
            Object key = row[ti.column];
            if (key != null) ti.tree.insert(key, rid);
        }
        rowCount++;
        modsSinceAnalyze++;
        return rid;
    }

    public void delete(Transaction tx, RecordId rid) {
        byte[] old = heap.read(rid);
        if (old == null) return;
        Object[] row = decode(old);
        heap.delete(rid, r -> tx.log(LogRecord.delete(tx.id(), name(), r, old)));
        for (TableIndex ti : indexes) {
            Object key = row[ti.column];
            if (key != null) ti.tree.delete(key, rid);
        }
        rowCount--;
        modsSinceAnalyze++;
    }

    /** Replaces a row (delete + insert, both logged); returns the new location. */
    public RecordId update(Transaction tx, RecordId rid, Object[] rawNew) {
        Object[] old = read(rid);
        if (old == null) throw new SqlException("Row vanished during update");
        Object[] row = prepare(rawNew);
        checkUnique(row, old);
        delete(tx, rid);
        return insertPrepared(tx, row);
    }

    // ------------------------------------------------------------------ undo (compensation)

    @Override
    public void undoInsert(Transaction tx, LogRecord op) {
        Object[] row = decode(op.data);
        heap.delete(op.rid, r -> tx.log(LogRecord.clr(tx.id(), name(), r, null, op.lsn)));
        for (TableIndex ti : indexes) {
            Object key = row[ti.column];
            if (key != null) ti.tree.delete(key, op.rid);
        }
        rowCount--;
    }

    @Override
    public void undoDelete(Transaction tx, LogRecord op) {
        Object[] row = decode(op.data);
        heap.putAt(op.rid, op.data, r -> tx.log(LogRecord.clr(tx.id(), name(), r, op.data, op.lsn)));
        for (TableIndex ti : indexes) {
            Object key = row[ti.column];
            if (key != null) ti.tree.insert(key, op.rid);
        }
        rowCount++;
    }

    // ------------------------------------------------------------------ lifecycle

    public void close() {
        for (TableIndex ti : indexes) ti.tree.close();
        heap.close();
    }

    /** Closes and deletes all files of this table. */
    public void destroy() {
        close();
        try {
            Files.deleteIfExists(dir.resolve(info.heapFile()));
            for (IndexInfo ii : info.indexes()) Files.deleteIfExists(dir.resolve(TableInfo.indexFile(ii.name())));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public String toString() {
        return "Table(" + name() + ", rows=" + rowCount + ")";
    }
}
