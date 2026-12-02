package com.harshkataria.minidb.storage;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Fixed-size page cache shared by all heap and index files, with LRU replacement and pin counts.
 * Dirty pages are written back on eviction or checkpoint; before any dirty page reaches disk the
 * {@code beforeWrite} hook runs so the write-ahead log is flushed first (the WAL rule).
 */
public final class BufferPool {

    /** A cached page. Callers must {@link #unpin} every frame they fetch. */
    public static final class Frame {
        final int fileId;
        final int pageNo;
        public final byte[] data = new byte[DiskManager.PAGE_SIZE];
        int pins;
        boolean dirty;

        Frame(int fileId, int pageNo) {
            this.fileId = fileId;
            this.pageNo = pageNo;
        }

        public int pageNo() {
            return pageNo;
        }
    }

    private final int capacity;
    private final Map<Long, Frame> frames = new LinkedHashMap<>(1024, 0.75f, true);
    private final List<DiskManager> files = new ArrayList<>();
    private Runnable beforeWrite = () -> { };
    private long hits;
    private long misses;
    private long evictions;

    public BufferPool(int capacityPages) {
        if (capacityPages < 8) throw new IllegalArgumentException("buffer pool needs at least 8 pages");
        this.capacity = capacityPages;
    }

    public void setBeforeWrite(Runnable hook) {
        this.beforeWrite = hook;
    }

    public synchronized int register(DiskManager dm) {
        files.add(dm);
        return files.size() - 1;
    }

    private static long key(int fileId, int pageNo) {
        return ((long) fileId << 32) | (pageNo & 0xFFFFFFFFL);
    }

    public synchronized Frame fetch(int fileId, int pageNo) {
        long k = key(fileId, pageNo);
        Frame f = frames.get(k);
        if (f != null) {
            hits++;
            f.pins++;
            return f;
        }
        misses++;
        makeRoom();
        f = new Frame(fileId, pageNo);
        files.get(fileId).read(pageNo, f.data);
        f.pins = 1;
        frames.put(k, f);
        return f;
    }

    public synchronized void unpin(Frame f, boolean dirty) {
        if (f.pins <= 0) throw new IllegalStateException("page not pinned");
        f.pins--;
        if (dirty) f.dirty = true;
    }

    public synchronized int allocatePage(int fileId) {
        return files.get(fileId).allocate();
    }

    public synchronized int numPages(int fileId) {
        return files.get(fileId).numPages();
    }

    public synchronized void ensurePage(int fileId, int pageNo) {
        files.get(fileId).ensure(pageNo);
    }

    private void makeRoom() {
        while (frames.size() >= capacity) {
            Iterator<Frame> it = frames.values().iterator();
            Frame victim = null;
            while (it.hasNext()) {
                Frame f = it.next();
                if (f.pins == 0) {
                    victim = f;
                    it.remove();
                    break;
                }
            }
            if (victim == null) throw new IllegalStateException("Buffer pool exhausted: all " + capacity + " pages are pinned");
            evictions++;
            writeIfDirty(victim);
        }
    }

    private void writeIfDirty(Frame f) {
        if (f.dirty) {
            beforeWrite.run();
            files.get(f.fileId).write(f.pageNo, f.data);
            f.dirty = false;
        }
    }

    /** Writes every dirty page of every file and fsyncs. */
    public synchronized void flushAll() {
        boolean any = false;
        for (Frame f : frames.values()) {
            if (f.dirty) any = true;
            writeIfDirty(f);
        }
        for (DiskManager dm : files) {
            if (dm != null && any) dm.sync();
        }
    }

    /** Flushes and drops all pages of one file, then closes it. */
    public synchronized void closeFile(int fileId) {
        Iterator<Frame> it = frames.values().iterator();
        while (it.hasNext()) {
            Frame f = it.next();
            if (f.fileId == fileId) {
                writeIfDirty(f);
                it.remove();
            }
        }
        DiskManager dm = files.get(fileId);
        if (dm != null) {
            dm.sync();
            dm.close();
            files.set(fileId, null);
        }
    }

    /** Drops all cached pages without writing them. Used to simulate a crash in tests. */
    public synchronized void discardAll() {
        frames.clear();
        for (int i = 0; i < files.size(); i++) {
            DiskManager dm = files.get(i);
            if (dm != null) {
                dm.close();
                files.set(i, null);
            }
        }
    }

    public synchronized long hits() { return hits; }
    public synchronized long misses() { return misses; }
    public synchronized long evictions() { return evictions; }
    public synchronized int cached() { return frames.size(); }
    public int capacity() { return capacity; }

    public synchronized void resetStats() {
        hits = 0;
        misses = 0;
        evictions = 0;
    }
}
