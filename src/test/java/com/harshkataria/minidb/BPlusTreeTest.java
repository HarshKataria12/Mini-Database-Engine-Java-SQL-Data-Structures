package com.harshkataria.minidb;

import com.harshkataria.minidb.index.BPlusTree;
import com.harshkataria.minidb.storage.BufferPool;
import com.harshkataria.minidb.storage.RecordId;
import com.harshkataria.minidb.types.DataType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Random;
import java.util.TreeMap;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.*;

class BPlusTreeTest {
    @TempDir
    Path dir;

    private static RecordId rid(int n) {
        return new RecordId(n / 100, n % 100);
    }

    private static List<Integer> keys(Iterator<BPlusTree.Entry> it) {
        List<Integer> out = new ArrayList<>();
        while (it.hasNext()) out.add((Integer) it.next().key());
        return out;
    }

    @Test
    void insertLookupAndOrderedScan() {
        BPlusTree t = BPlusTree.open(new BufferPool(64), dir.resolve("a.idx"), DataType.INT, 4);
        Random rnd = new Random(3);
        List<Integer> ks = new ArrayList<>();
        for (int i = 0; i < 500; i++) ks.add(i);
        java.util.Collections.shuffle(ks, rnd);
        for (int k : ks) assertTrue(t.insert(k, rid(k)));
        assertEquals(500, t.size());
        assertTrue(t.height() >= 4, "order-4 tree with 500 keys must be deep");
        t.checkInvariants();
        for (int k = 0; k < 500; k++) assertEquals(List.of(rid(k)), t.lookup(k));
        assertTrue(t.lookup(1000).isEmpty());
        List<Integer> scanned = keys(t.scanAll());
        for (int i = 0; i < 500; i++) assertEquals(i, scanned.get(i));
        assertEquals(List.of(10, 11, 12), keys(t.range(10, true, 12, true)));
        assertEquals(List.of(11), keys(t.range(10, false, 12, false)));
        assertEquals(List.of(498, 499), keys(t.range(498, true, null, true)));
        assertEquals(List.of(0, 1), keys(t.range(null, true, 1, true)));
        assertEquals(0, t.minKey());
        assertEquals(499, t.maxKey());
    }

    @Test
    void duplicateKeysAndExactPairSemantics() {
        BPlusTree t = BPlusTree.open(new BufferPool(64), dir.resolve("d.idx"), DataType.INT, 4);
        for (int i = 0; i < 100; i++) assertTrue(t.insert(7, rid(i)));
        assertFalse(t.insert(7, rid(5)), "same (key,rid) twice is a no-op");
        assertEquals(100, t.size());
        assertEquals(100, t.lookup(7).size());
        assertEquals(1, t.countDistinctKeys());
        assertTrue(t.delete(7, rid(50)));
        assertFalse(t.delete(7, rid(50)));
        assertEquals(99, t.lookup(7).size());
        t.checkInvariants();
    }

    @Test
    void randomizedAgainstTreeSetModel() {
        for (int order : new int[]{3, 4, 5, 8, 32}) {
            BPlusTree t = BPlusTree.open(new BufferPool(256), dir.resolve("r" + order + ".idx"), DataType.INT, order);
            TreeSet<Long> model = new TreeSet<>(); // key * 100000 + ridNumber
            Random rnd = new Random(order);
            for (int step = 0; step < 6000; step++) {
                int key = rnd.nextInt(300);
                int r = rnd.nextInt(5);
                long code = key * 100000L + r;
                if (rnd.nextInt(100) < 55) {
                    assertEquals(model.add(code), t.insert(key, rid(r)), "insert " + key + "/" + r + " order " + order);
                } else {
                    assertEquals(model.remove(code), t.delete(key, rid(r)), "delete " + key + "/" + r + " order " + order);
                }
                if (step % 500 == 0) {
                    t.checkInvariants();
                    assertEquals(model.size(), t.size());
                }
            }
            t.checkInvariants();
            List<Long> actual = new ArrayList<>();
            for (Iterator<BPlusTree.Entry> it = t.scanAll(); it.hasNext(); ) {
                BPlusTree.Entry e = it.next();
                actual.add(((Integer) e.key()) * 100000L + (e.rid().page() * 100 + e.rid().slot()));
            }
            assertEquals(new ArrayList<>(model), actual, "order " + order);
            for (int probe = 0; probe < 50; probe++) {
                int lo = rnd.nextInt(300), hi = lo + rnd.nextInt(60);
                long expected = model.subSet(lo * 100000L, true, hi * 100000L + 99999, true).size();
                long got = 0;
                for (Iterator<BPlusTree.Entry> it = t.range(lo, true, hi, true); it.hasNext(); it.next()) got++;
                assertEquals(expected, got, "range " + lo + ".." + hi);
            }
        }
    }

    @Test
    void deletingEverythingCollapsesTheTree() {
        BPlusTree t = BPlusTree.open(new BufferPool(128), dir.resolve("c.idx"), DataType.INT, 4);
        for (int i = 0; i < 1000; i++) t.insert(i, rid(i));
        int tall = t.height();
        assertTrue(tall > 3);
        List<Integer> order = new ArrayList<>();
        for (int i = 0; i < 1000; i++) order.add(i);
        java.util.Collections.shuffle(order, new Random(9));
        for (int i = 0; i < order.size(); i++) {
            assertTrue(t.delete(order.get(i), rid(order.get(i))));
            if (i % 100 == 0) t.checkInvariants();
        }
        assertEquals(0, t.size());
        assertEquals(1, t.height());
        assertFalse(t.scanAll().hasNext());
        assertNull(t.minKey());
        t.checkInvariants();
        for (int i = 0; i < 100; i++) t.insert(i, rid(i)); // still usable
        t.checkInvariants();
    }

    @Test
    void freedPagesAreRecycled() throws IOException {
        Path file = dir.resolve("f.idx");
        BufferPool pool = new BufferPool(256);
        BPlusTree t = BPlusTree.open(pool, file, DataType.INT, 4);
        for (int round = 0; round < 6; round++) {
            for (int i = 0; i < 400; i++) t.insert(i, rid(i));
            for (int i = 0; i < 400; i++) t.delete(i, rid(i));
        }
        t.close();
        long size = Files.size(file);
        assertTrue(size < 4096L * 400, "index file grew unbounded: " + size + " bytes");
    }

    @Test
    void persistsAcrossReopen() {
        Path file = dir.resolve("p.idx");
        BufferPool pool = new BufferPool(64);
        BPlusTree t = BPlusTree.open(pool, file, DataType.VARCHAR, 0);
        for (int i = 0; i < 2000; i++) t.insert("key-" + String.format("%05d", i), rid(i));
        t.close();

        BPlusTree again = BPlusTree.open(new BufferPool(64), file, DataType.VARCHAR, 0);
        assertEquals(2000, again.size());
        assertEquals(List.of(rid(1234)), again.lookup("key-01234"));
        assertEquals("key-00000", again.minKey());
        assertEquals("key-01999", again.maxKey());
        again.checkInvariants();
        again.close();
    }

    @Test
    void numericKeysCompareAcrossTypes() {
        BPlusTree t = BPlusTree.open(new BufferPool(64), dir.resolve("n.idx"), DataType.BIGINT, 4);
        for (long i = 0; i < 100; i++) t.insert(i, rid((int) i));
        assertEquals(List.of(rid(5)), t.lookup(5));          // Integer probe against BIGINT keys
        assertEquals(List.of(rid(5)), t.lookup(5.0));        // Double probe
        assertEquals(3, keysCount(t.range(2.5, true, 5.5, true)));
    }

    private static int keysCount(Iterator<BPlusTree.Entry> it) {
        int n = 0;
        while (it.hasNext()) { it.next(); n++; }
        return n;
    }

    @Test
    void rejectsNullAndOversizedKeys() {
        BPlusTree t = BPlusTree.open(new BufferPool(64), dir.resolve("v.idx"), DataType.VARCHAR, 0);
        assertThrows(SqlException.class, () -> t.insert(null, rid(1)));
        assertThrows(SqlException.class, () -> t.insert("x".repeat(101), rid(1)));
        assertTrue(t.insert("x".repeat(100), rid(1)));
    }
}
