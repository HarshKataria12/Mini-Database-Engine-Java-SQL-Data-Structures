package com.harshkataria.minidb.tx;

/** Implemented by tables so a {@link Transaction} can reverse its own changes. */
public interface UndoTarget {
    /** Reverses an INSERT (removes the row and its index entries) and logs a compensation record. */
    void undoInsert(Transaction tx, LogRecord op);

    /** Reverses a DELETE (restores the row and its index entries) and logs a compensation record. */
    void undoDelete(Transaction tx, LogRecord op);
}
