package com.harshkataria.minidb.storage;

import com.harshkataria.minidb.SqlException;

import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.NoSuchElementException;
import java.util.Set;

/** An unordered collection of variable-length records stored in slotted pages. */
public final class HeapFile {
    /** A record together with its address. */
    public record Entry(RecordId rid, byte[] data) {}

    private final BufferPool pool;
    private final int fileId;
    private final DiskManager dm;
    private int lastPage;
    private final Set<Integer> spacePages = new LinkedHashSet<>();

    private HeapFile(BufferPool pool, DiskManager dm) {
        this.pool = pool;
        this.dm = dm;
        this.fileId = pool.register(dm);
    }

    public static HeapFile open(BufferPool pool, Path path) {
        HeapFile h = new HeapFile(pool, new DiskManager(path));
        h.rebuildSpaceMap();
        return h;
    }

    private void rebuildSpaceMap() {
        spacePages.clear();
        int n = pool.numPages(fileId);
        lastPage = n - 1;
        for (int p = 0; p < n; p++) {
            BufferPool.Frame f = pool.fetch(fileId, p);
            try {
                if (SlottedPage.totalFree(f.data) >= 64 && p != lastPage) spacePages.add(p);
            } finally {
                pool.unpin(f, false);
            }
        }
    }

    public int numPages() {
        return pool.numPages(fileId);
    }

    public RecordId insert(byte[] rec, HeapLogger logger) {
        if (rec.length > SlottedPage.MAX_RECORD) throw new SqlException("Row too large for a page");
        if (lastPage >= 0) {
            RecordId r = tryInsert(lastPage, rec, logger);
            if (r != null) return r;
        }
        for (Iterator<Integer> it = spacePages.iterator(); it.hasNext(); ) {
            int p = it.next();
            RecordId r = tryInsert(p, rec, logger);
            if (r != null) return r;
            it.remove();
        }
        int p = pool.allocatePage(fileId);
        lastPage = p;
        RecordId r = tryInsert(p, rec, logger);
        if (r == null) throw new IllegalStateException("record does not fit in an empty page");
        return r;
    }

    private RecordId tryInsert(int page, byte[] rec, HeapLogger logger) {
        BufferPool.Frame f = pool.fetch(fileId, page);
        boolean dirty = false;
        try {
            int slot = SlottedPage.insert(f.data, rec);
            if (slot < 0) return null;
            dirty = true;
            RecordId rid = new RecordId(page, slot);
            if (logger != null) SlottedPage.setLsn(f.data, logger.log(rid));
            return rid;
        } finally {
            pool.unpin(f, dirty);
        }
    }

    /** Writes a record to a specific slot (used when undoing a delete). */
    public void putAt(RecordId rid, byte[] rec, HeapLogger logger) {
        pool.ensurePage(fileId, rid.page());
        BufferPool.Frame f = pool.fetch(fileId, rid.page());
        try {
            SlottedPage.putAt(f.data, rid.slot(), rec);
            if (logger != null) SlottedPage.setLsn(f.data, logger.log(rid));
        } finally {
            pool.unpin(f, true);
        }
    }

    public byte[] read(RecordId rid) {
        if (rid.page() < 0 || rid.page() >= pool.numPages(fileId)) return null;
        BufferPool.Frame f = pool.fetch(fileId, rid.page());
        try {
            return SlottedPage.get(f.data, rid.slot());
        } finally {
            pool.unpin(f, false);
        }
    }

    public boolean delete(RecordId rid, HeapLogger logger) {
        if (rid.page() < 0 || rid.page() >= pool.numPages(fileId)) return false;
        BufferPool.Frame f = pool.fetch(fileId, rid.page());
        boolean changed = false;
        try {
            changed = SlottedPage.delete(f.data, rid.slot());
            if (changed) {
                if (logger != null) SlottedPage.setLsn(f.data, logger.log(rid));
                if (rid.page() != lastPage) spacePages.add(rid.page());
            }
            return changed;
        } finally {
            pool.unpin(f, changed);
        }
    }

    /** Redo of a logged put: applied only if the page has not already seen this LSN. */
    public void redoPut(RecordId rid, byte[] rec, long lsn) {
        pool.ensurePage(fileId, rid.page());
        BufferPool.Frame f = pool.fetch(fileId, rid.page());
        boolean dirty = false;
        try {
            if (SlottedPage.lsn(f.data) >= lsn) return;
            SlottedPage.putAt(f.data, rid.slot(), rec);
            SlottedPage.setLsn(f.data, lsn);
            dirty = true;
        } finally {
            pool.unpin(f, dirty);
        }
    }

    /** Redo of a logged delete: applied only if the page has not already seen this LSN. */
    public void redoDelete(RecordId rid, long lsn) {
        pool.ensurePage(fileId, rid.page());
        BufferPool.Frame f = pool.fetch(fileId, rid.page());
        boolean dirty = false;
        try {
            if (SlottedPage.lsn(f.data) >= lsn) return;
            SlottedPage.delete(f.data, rid.slot());
            SlottedPage.setLsn(f.data, lsn);
            dirty = true;
        } finally {
            pool.unpin(f, dirty);
        }
    }

    /** Recomputes the free-space bookkeeping after recovery changed pages behind our back. */
    public void refresh() {
        rebuildSpaceMap();
    }

    public long countRows() {
        long n = 0;
        int pages = pool.numPages(fileId);
        for (int p = 0; p < pages; p++) {
            BufferPool.Frame f = pool.fetch(fileId, p);
            try {
                for (int s = 0, ns = SlottedPage.numSlots(f.data); s < ns; s++) {
                    if (SlottedPage.isLive(f.data, s)) n++;
                }
            } finally {
                pool.unpin(f, false);
            }
        }
        return n;
    }

    /** Sequential scan. Loads one page at a time, so it is safe to hold across other operations. */
    public Iterator<Entry> scan() {
        return new Iterator<>() {
            private int page = 0;
            private final Deque<Entry> buffer = new ArrayDeque<>();

            @Override
            public boolean hasNext() {
                while (buffer.isEmpty() && page < pool.numPages(fileId)) {
                    BufferPool.Frame f = pool.fetch(fileId, page);
                    try {
                        for (int s = 0, ns = SlottedPage.numSlots(f.data); s < ns; s++) {
                            byte[] rec = SlottedPage.get(f.data, s);
                            if (rec != null) buffer.add(new Entry(new RecordId(page, s), rec));
                        }
                    } finally {
                        pool.unpin(f, false);
                    }
                    page++;
                }
                return !buffer.isEmpty();
            }

            @Override
            public Entry next() {
                if (!hasNext()) throw new NoSuchElementException();
                return buffer.poll();
            }
        };
    }

    public void close() {
        pool.closeFile(fileId);
    }
}
