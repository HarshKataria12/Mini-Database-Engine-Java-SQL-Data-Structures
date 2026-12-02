package com.harshkataria.minidb.storage;

/**
 * Callback invoked by {@link HeapFile} while the target page is still pinned, so the WAL record is
 * appended before the page can be written to disk. Returns the record's LSN, which is stamped into
 * the page header (pageLSN) to make redo idempotent.
 */
@FunctionalInterface
public interface HeapLogger {
    long log(RecordId rid);
}
