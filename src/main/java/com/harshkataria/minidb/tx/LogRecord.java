package com.harshkataria.minidb.tx;

import com.harshkataria.minidb.storage.RecordId;

/**
 * One write-ahead log record.
 *
 * <ul>
 *   <li>{@code INSERT}: row bytes written to {@code rid} ({@code data} = after-image)</li>
 *   <li>{@code DELETE}: row removed from {@code rid} ({@code data} = before-image, needed for undo)</li>
 *   <li>{@code CLR}: compensation record written while rolling back; {@code data == null} means "slot
 *       emptied", otherwise "slot restored to data". {@code undoneLsn} points at the record it reverses.</li>
 * </ul>
 */
public final class LogRecord {
    public enum Type { BEGIN, COMMIT, ABORT, INSERT, DELETE, CLR }

    public long lsn;
    public final Type type;
    public final long txnId;
    public final String table;
    public final RecordId rid;
    public final byte[] data;
    public final long undoneLsn;

    public LogRecord(Type type, long txnId, String table, RecordId rid, byte[] data, long undoneLsn) {
        this.type = type;
        this.txnId = txnId;
        this.table = table;
        this.rid = rid;
        this.data = data;
        this.undoneLsn = undoneLsn;
    }

    public static LogRecord control(Type type, long txnId) {
        return new LogRecord(type, txnId, "", new RecordId(0, 0), null, 0);
    }

    public static LogRecord insert(long txn, String table, RecordId rid, byte[] after) {
        return new LogRecord(Type.INSERT, txn, table, rid, after, 0);
    }

    public static LogRecord delete(long txn, String table, RecordId rid, byte[] before) {
        return new LogRecord(Type.DELETE, txn, table, rid, before, 0);
    }

    public static LogRecord clr(long txn, String table, RecordId rid, byte[] restored, long undoneLsn) {
        return new LogRecord(Type.CLR, txn, table, rid, restored, undoneLsn);
    }

    public boolean isDataOp() {
        return type == Type.INSERT || type == Type.DELETE;
    }

    @Override
    public String toString() {
        return type + "(lsn=" + lsn + ", txn=" + txnId + (table.isEmpty() ? "" : ", " + table + rid) + ")";
    }
}
