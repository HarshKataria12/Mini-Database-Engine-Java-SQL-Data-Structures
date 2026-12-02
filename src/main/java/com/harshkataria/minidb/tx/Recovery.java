package com.harshkataria.minidb.tx;

import com.harshkataria.minidb.storage.HeapFile;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * Crash recovery in the style of ARIES (without checkpoints inside the log):
 *
 * <ol>
 *   <li><b>Analysis</b> - find transactions that finished (COMMIT or ABORT) and "losers" that did not.</li>
 *   <li><b>Redo</b> - repeat history: re-apply every logged change, skipping pages whose pageLSN shows
 *       they already contain it, so redo is idempotent.</li>
 *   <li><b>Undo</b> - roll back loser transactions newest-first, skipping operations that were already
 *       compensated by a CLR before the crash.</li>
 * </ol>
 *
 * Indexes are not logged; the caller rebuilds them from the recovered heap files.
 */
public final class Recovery {

    /** Summary of a recovery run, reported to the user and used by tests. */
    public record Report(int records, int redone, int committed, int rolledBackAtRuntime, int losers, int undone) {
        @Override
        public String toString() {
            return "recovery: " + records + " log records, " + redone + " redone, " + committed + " committed txns, "
                    + losers + " in-flight txns rolled back (" + undone + " operations undone)";
        }
    }

    private Recovery() {}

    public static Report run(List<LogRecord> log, Function<String, HeapFile> heaps) {
        Set<Long> finished = new HashSet<>();
        Set<Long> committed = new HashSet<>();
        int aborted = 0;
        for (LogRecord r : log) {
            switch (r.type) {
                case COMMIT: finished.add(r.txnId); committed.add(r.txnId); break;
                case ABORT: finished.add(r.txnId); aborted++; break;
                case INSERT:
                case DELETE:
                case CLR: break;
                default: break;
            }
        }

        int redone = 0;
        for (LogRecord r : log) {
            if (!r.isDataOp() && r.type != LogRecord.Type.CLR) continue;
            HeapFile h = heaps.apply(r.table);
            if (h == null) continue;
            if (r.type == LogRecord.Type.INSERT || (r.type == LogRecord.Type.CLR && r.data != null)) {
                h.redoPut(r.rid, r.data, r.lsn);
            } else {
                h.redoDelete(r.rid, r.lsn);
            }
            redone++;
        }

        // Undo losers: collect their uncompensated operations, newest first.
        Set<Long> compensated = new HashSet<>();
        for (LogRecord r : log) {
            if (r.type == LogRecord.Type.CLR) compensated.add(r.undoneLsn);
        }
        List<LogRecord> toUndo = new ArrayList<>();
        Map<Long, Boolean> loserSet = new HashMap<>();
        for (LogRecord r : log) {
            if (r.isDataOp() && !finished.contains(r.txnId)) {
                loserSet.put(r.txnId, true);
                if (!compensated.contains(r.lsn)) toUndo.add(r);
            }
        }
        int undone = 0;
        for (int i = toUndo.size() - 1; i >= 0; i--) {
            LogRecord r = toUndo.get(i);
            HeapFile h = heaps.apply(r.table);
            if (h == null) continue;
            if (r.type == LogRecord.Type.INSERT) h.delete(r.rid, null);
            else h.putAt(r.rid, r.data, null);
            undone++;
        }
        for (HeapFile h : new HashSet<>(heapsTouched(log, heaps))) h.refresh();
        return new Report(log.size(), redone, committed.size(), aborted, loserSet.size(), undone);
    }

    private static Set<HeapFile> heapsTouched(List<LogRecord> log, Function<String, HeapFile> heaps) {
        Set<HeapFile> out = new HashSet<>();
        for (LogRecord r : log) {
            if (!r.table.isEmpty()) {
                HeapFile h = heaps.apply(r.table);
                if (h != null) out.add(h);
            }
        }
        return out;
    }
}
