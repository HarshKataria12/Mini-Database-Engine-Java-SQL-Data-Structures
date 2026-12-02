package com.harshkataria.minidb;

/**
 * Tunable engine settings.
 *
 * @param bufferPoolPages   number of 4 KiB pages cached in memory (default 2048 = 8 MiB)
 * @param syncOnCommit      fsync the write-ahead log at every commit (durable); disable only for benchmarks
 * @param checkpointLogBytes checkpoint automatically once the log grows beyond this size
 */
public record Options(int bufferPoolPages, boolean syncOnCommit, long checkpointLogBytes) {
    public static Options defaults() {
        return new Options(2048, true, 8L << 20);
    }

    public Options withBufferPoolPages(int pages) {
        return new Options(pages, syncOnCommit, checkpointLogBytes);
    }

    public Options withSyncOnCommit(boolean sync) {
        return new Options(bufferPoolPages, sync, checkpointLogBytes);
    }
}
