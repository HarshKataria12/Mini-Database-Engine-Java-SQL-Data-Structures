package com.harshkataria.minidb.tx;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

/**
 * A running transaction. It remembers the data operations it logged so they can be undone, either for a
 * full ROLLBACK or back to a statement-level mark when a single statement fails.
 */
public final class Transaction {
    private final long id;
    private final LogManager log;
    private final Function<String, UndoTarget> tables;
    private final List<LogRecord> ops = new ArrayList<>();
    private boolean began;

    public Transaction(long id, LogManager log, Function<String, UndoTarget> tables) {
        this.id = id;
        this.log = log;
        this.tables = tables;
    }

    public long id() { return id; }

    /** Appends a record for this transaction, writing BEGIN lazily before the first data operation. */
    public long log(LogRecord r) {
        if (!began) {
            log.append(LogRecord.control(LogRecord.Type.BEGIN, id));
            began = true;
        }
        long lsn = log.append(r);
        if (r.isDataOp()) ops.add(r);
        return lsn;
    }

    public int mark() {
        return ops.size();
    }

    public int operationCount() {
        return ops.size();
    }

    /** Undoes operations (newest first) until only {@code mark} remain. */
    public void rollbackTo(int mark) {
        for (int i = ops.size() - 1; i >= mark; i--) {
            LogRecord op = ops.remove(i);
            UndoTarget t = tables.apply(op.table);
            if (t == null) continue;
            if (op.type == LogRecord.Type.INSERT) t.undoInsert(this, op);
            else t.undoDelete(this, op);
        }
    }

    public void commit() {
        if (began) {
            log.append(LogRecord.control(LogRecord.Type.COMMIT, id));
            log.flushAndSync();
        }
        ops.clear();
    }

    public void rollback() {
        rollbackTo(0);
        if (began) {
            log.append(LogRecord.control(LogRecord.Type.ABORT, id));
            log.flush();
        }
    }
}
