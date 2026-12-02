package com.harshkataria.minidb;

import com.harshkataria.minidb.storage.BufferPool;
import com.harshkataria.minidb.storage.DiskManager;
import com.harshkataria.minidb.storage.HeapFile;
import com.harshkataria.minidb.storage.RecordId;
import com.harshkataria.minidb.storage.SlottedPage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

class StorageTest {
    @TempDir
    Path dir;

    @Test
    void slottedPageInsertGetDelete() {
        byte[] page = new byte[DiskManager.PAGE_SIZE];
        int a = SlottedPage.insert(page, "hello".getBytes());
        int b = SlottedPage.insert(page, "world!".getBytes());
        assertEquals(0, a);
        assertEquals(1, b);
        assertArrayEquals("hello".getBytes(), SlottedPage.get(page, a));
        assertTrue(SlottedPage.delete(page, a));
        assertNull(SlottedPage.get(page, a));
        assertFalse(SlottedPage.delete(page, a));
        // freed slot is reused
        assertEquals(0, SlottedPage.insert(page, "again".getBytes()));
        assertArrayEquals("world!".getBytes(), SlottedPage.get(page, b));
    }

    @Test
    void slottedPageFillsUpAndCompacts() {
        byte[] page = new byte[DiskManager.PAGE_SIZE];
        byte[] rec = new byte[100];
        List<Integer> slots = new ArrayList<>();
        int s;
        while ((s = SlottedPage.insert(page, rec)) >= 0) slots.add(s);
        assertTrue(slots.size() >= 35 && slots.size() <= 40, "unexpected capacity " + slots.size());
        assertEquals(-1, SlottedPage.insert(page, new byte[100]));
        // free every other record: space is fragmented but total free is enough, so insert must compact
        for (int i = 0; i < slots.size(); i += 2) SlottedPage.delete(page, slots.get(i));
        byte[] big = new byte[500];
        java.util.Arrays.fill(big, (byte) 7);
        int slot = SlottedPage.insert(page, big);
        assertTrue(slot >= 0, "compaction should have made room");
        assertArrayEquals(big, SlottedPage.get(page, slot));
        for (int i = 1; i < slots.size(); i += 2) {
            if (slots.get(i) != slot) assertArrayEquals(rec, SlottedPage.get(page, slots.get(i)));
        }
    }

    @Test
    void slottedPagePutAtExtendsDirectory() {
        byte[] page = new byte[DiskManager.PAGE_SIZE];
        SlottedPage.putAt(page, 5, "five".getBytes());
        assertEquals(6, SlottedPage.numSlots(page));
        assertNull(SlottedPage.get(page, 2));
        assertArrayEquals("five".getBytes(), SlottedPage.get(page, 5));
        SlottedPage.putAt(page, 5, "FIVE!".getBytes()); // overwrite
        assertArrayEquals("FIVE!".getBytes(), SlottedPage.get(page, 5));
    }

    @Test
    void pageLsnRoundTrips() {
        byte[] page = new byte[DiskManager.PAGE_SIZE];
        SlottedPage.setLsn(page, 0x1122334455667788L);
        assertEquals(0x1122334455667788L, SlottedPage.lsn(page));
    }

    @Test
    void bufferPoolEvictsAndWritesBackDirtyPages() {
        BufferPool pool = new BufferPool(8);
        DiskManager dm = new DiskManager(dir.resolve("f.dat"));
        int file = pool.register(dm);
        for (int p = 0; p < 40; p++) {
            assertEquals(p, pool.allocatePage(file));
            BufferPool.Frame f = pool.fetch(file, p);
            f.data[0] = (byte) (p + 1);
            pool.unpin(f, true);
        }
        assertTrue(pool.cached() <= 8);
        assertTrue(pool.evictions() >= 32);
        for (int p = 0; p < 40; p++) {
            BufferPool.Frame f = pool.fetch(file, p);
            assertEquals((byte) (p + 1), f.data[0], "page " + p + " lost its data");
            pool.unpin(f, false);
        }
        pool.closeFile(file);
    }

    @Test
    void bufferPoolFailsWhenEverythingIsPinned() {
        BufferPool pool = new BufferPool(8);
        int file = pool.register(new DiskManager(dir.resolve("g.dat")));
        for (int p = 0; p < 8; p++) pool.fetch(file, p);
        assertThrows(IllegalStateException.class, () -> pool.fetch(file, 100));
    }

    @Test
    void bufferPoolInvokesWalHookBeforeWritingDirtyPage() {
        BufferPool pool = new BufferPool(8);
        int file = pool.register(new DiskManager(dir.resolve("h.dat")));
        int[] calls = {0};
        pool.setBeforeWrite(() -> calls[0]++);
        BufferPool.Frame f = pool.fetch(file, 0);
        pool.unpin(f, true);
        assertEquals(0, calls[0]);
        pool.flushAll();
        assertEquals(1, calls[0]);
    }

    @Test
    void heapFileInsertReadDeleteScanAndReopen() {
        Path path = dir.resolve("t.tbl");
        BufferPool pool = new BufferPool(16);
        HeapFile heap = HeapFile.open(pool, path);
        Map<RecordId, byte[]> expected = new HashMap<>();
        Random rnd = new Random(1);
        for (int i = 0; i < 3000; i++) {
            byte[] rec = new byte[20 + rnd.nextInt(200)];
            rnd.nextBytes(rec);
            expected.put(heap.insert(rec, null), rec);
        }
        assertTrue(heap.numPages() > 10);
        List<RecordId> all = new ArrayList<>(expected.keySet());
        for (int i = 0; i < all.size(); i += 3) {
            assertTrue(heap.delete(all.get(i), null));
            expected.remove(all.get(i));
        }
        for (int i = 0; i < 500; i++) { // inserts reuse freed space
            byte[] rec = new byte[50];
            rnd.nextBytes(rec);
            expected.put(heap.insert(rec, null), rec);
        }
        assertEquals(expected.size(), heap.countRows());
        int seen = 0;
        for (Iterator<HeapFile.Entry> it = heap.scan(); it.hasNext(); ) {
            HeapFile.Entry e = it.next();
            assertArrayEquals(expected.get(e.rid()), e.data());
            seen++;
        }
        assertEquals(expected.size(), seen);
        heap.close();

        HeapFile again = HeapFile.open(new BufferPool(16), path);
        assertEquals(expected.size(), again.countRows());
        for (Map.Entry<RecordId, byte[]> e : expected.entrySet()) assertArrayEquals(e.getValue(), again.read(e.getKey()));
        again.close();
    }
}
