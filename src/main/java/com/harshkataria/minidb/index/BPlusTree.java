package com.harshkataria.minidb.index;

import com.harshkataria.minidb.SqlException;
import com.harshkataria.minidb.storage.BufferPool;
import com.harshkataria.minidb.storage.DiskManager;
import com.harshkataria.minidb.storage.RecordId;
import com.harshkataria.minidb.types.DataType;
import com.harshkataria.minidb.types.Values;

import java.nio.BufferOverflowException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;

/**
 * A persistent, page-based B+ Tree mapping {@code key -> RecordId}.
 *
 * <p>Every node is one 4 KiB page managed through the shared {@link BufferPool}. Leaves are chained
 * for range scans. Duplicate keys are supported by ordering entries on {@code (key, rid)}, so the
 * tree behaves like a unique tree on the composite and every operation stays O(log n).
 * Deletion rebalances by borrowing from or merging with a sibling, and freed pages are recycled
 * through a free list stored in the meta page (page 0).
 */
public final class BPlusTree {

    /** An index entry: the indexed value and the row it points to. */
    public record Entry(Object key, RecordId rid) {}

    private static final int MAGIC = 0x42505431;
    private static final int DEFAULT_FIXED_ORDER = 200;
    private static final int DEFAULT_VARCHAR_ORDER = 32;
    /** Longest VARCHAR value (in UTF-8 bytes) that may be indexed. */
    public static final int MAX_VARCHAR_KEY_BYTES = 100;

    private static final class Node {
        final int id;
        final boolean leaf;
        List<Entry> keys = new ArrayList<>();
        List<Integer> children = new ArrayList<>();
        int next;

        Node(int id, boolean leaf) {
            this.id = id;
            this.leaf = leaf;
        }
    }

    private record Split(Entry key, int rightId) {}

    private final BufferPool pool;
    private final int fileId;
    private final DataType keyType;
    private int root;
    private int maxKeys;
    private int height;
    private int freeHead;
    private long size;
    private boolean deleted;
    private boolean inserted;

    private BPlusTree(BufferPool pool, int fileId, DataType keyType) {
        this.pool = pool;
        this.fileId = fileId;
        this.keyType = keyType;
    }

    /**
     * Opens (or creates) an index file.
     *
     * @param maxKeysOverride maximum keys per node, or 0 for the default; small values are used by tests
     *                        to force deep trees. Ignored when the file already exists.
     */
    public static BPlusTree open(BufferPool pool, Path file, DataType keyType, int maxKeysOverride) {
        DiskManager dm = new DiskManager(file);
        int fileId = pool.register(dm);
        BPlusTree t = new BPlusTree(pool, fileId, keyType);
        if (dm.numPages() == 0) {
            t.maxKeys = maxKeysOverride > 0 ? maxKeysOverride
                    : (keyType == DataType.VARCHAR ? DEFAULT_VARCHAR_ORDER : DEFAULT_FIXED_ORDER);
            if (t.maxKeys < 3) throw new IllegalArgumentException("maxKeys must be >= 3");
            pool.allocatePage(fileId); // page 0: meta
            t.root = pool.allocatePage(fileId);
            t.height = 1;
            t.save(new Node(t.root, true));
            t.saveMeta();
        } else {
            t.loadMeta();
        }
        return t;
    }

    // ---------------------------------------------------------------- meta & node I/O

    private void loadMeta() {
        BufferPool.Frame f = pool.fetch(fileId, 0);
        try {
            ByteBuffer b = ByteBuffer.wrap(f.data);
            if (b.getInt() != MAGIC) throw new IllegalStateException("Not a MiniDB index file");
            root = b.getInt();
            maxKeys = b.getInt();
            height = b.getInt();
            freeHead = b.getInt();
            size = b.getLong();
        } finally {
            pool.unpin(f, false);
        }
    }

    private void saveMeta() {
        BufferPool.Frame f = pool.fetch(fileId, 0);
        try {
            ByteBuffer b = ByteBuffer.wrap(f.data);
            b.putInt(MAGIC).putInt(root).putInt(maxKeys).putInt(height).putInt(freeHead).putLong(size);
        } finally {
            pool.unpin(f, true);
        }
    }

    private Node load(int id) {
        BufferPool.Frame f = pool.fetch(fileId, id);
        try {
            ByteBuffer b = ByteBuffer.wrap(f.data);
            Node n = new Node(id, b.get() == 1);
            int count = b.getShort() & 0xFFFF;
            n.next = b.getInt();
            if (n.leaf) {
                for (int i = 0; i < count; i++) n.keys.add(readEntry(b));
            } else {
                n.children.add(b.getInt());
                for (int i = 0; i < count; i++) {
                    n.keys.add(readEntry(b));
                    n.children.add(b.getInt());
                }
            }
            return n;
        } finally {
            pool.unpin(f, false);
        }
    }

    private void save(Node n) {
        BufferPool.Frame f = pool.fetch(fileId, n.id);
        try {
            ByteBuffer b = ByteBuffer.wrap(f.data);
            b.put((byte) (n.leaf ? 1 : 2));
            b.putShort((short) n.keys.size());
            b.putInt(n.next);
            if (n.leaf) {
                for (Entry e : n.keys) writeEntry(b, e);
            } else {
                b.putInt(n.children.get(0));
                for (int i = 0; i < n.keys.size(); i++) {
                    writeEntry(b, n.keys.get(i));
                    b.putInt(n.children.get(i + 1));
                }
            }
        } catch (BufferOverflowException ex) {
            throw new IllegalStateException("B+ tree node overflow", ex);
        } finally {
            pool.unpin(f, true);
        }
    }

    private void writeEntry(ByteBuffer b, Entry e) {
        Object k = e.key();
        switch (keyType) {
            case INT: b.putInt((Integer) k); break;
            case BIGINT: b.putLong((Long) k); break;
            case DOUBLE: b.putDouble((Double) k); break;
            case BOOLEAN: b.put((byte) ((Boolean) k ? 1 : 0)); break;
            case VARCHAR: {
                byte[] s = ((String) k).getBytes(StandardCharsets.UTF_8);
                b.putShort((short) s.length);
                b.put(s);
                break;
            }
            default: throw new IllegalStateException();
        }
        b.putInt(e.rid().page());
        b.putShort((short) e.rid().slot());
    }

    private Entry readEntry(ByteBuffer b) {
        Object k;
        switch (keyType) {
            case INT: k = b.getInt(); break;
            case BIGINT: k = b.getLong(); break;
            case DOUBLE: k = b.getDouble(); break;
            case BOOLEAN: k = b.get() != 0; break;
            case VARCHAR: {
                int len = b.getShort() & 0xFFFF;
                k = new String(b.array(), b.arrayOffset() + b.position(), len, StandardCharsets.UTF_8);
                b.position(b.position() + len);
                break;
            }
            default: throw new IllegalStateException();
        }
        int page = b.getInt();
        int slot = b.getShort() & 0xFFFF;
        return new Entry(k, new RecordId(page, slot));
    }

    private int allocate() {
        if (freeHead != 0) {
            int id = freeHead;
            BufferPool.Frame f = pool.fetch(fileId, id);
            try {
                freeHead = ByteBuffer.wrap(f.data).getInt();
            } finally {
                pool.unpin(f, false);
            }
            return id;
        }
        return pool.allocatePage(fileId);
    }

    private void freePage(int id) {
        BufferPool.Frame f = pool.fetch(fileId, id);
        try {
            java.util.Arrays.fill(f.data, (byte) 0);
            ByteBuffer.wrap(f.data).putInt(freeHead);
        } finally {
            pool.unpin(f, true);
        }
        freeHead = id;
    }

    // ---------------------------------------------------------------- ordering helpers

    private static int cmp(Entry a, Entry b) {
        int c = Values.compare(a.key(), b.key());
        return c != 0 ? c : a.rid().compareTo(b.rid());
    }

    /** First index whose entry is >= e. */
    private static int lowerBound(List<Entry> keys, Entry e) {
        int lo = 0, hi = keys.size();
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (cmp(keys.get(mid), e) < 0) lo = mid + 1; else hi = mid;
        }
        return lo;
    }

    /** First index whose entry is > e. */
    private static int upperBound(List<Entry> keys, Entry e) {
        int lo = 0, hi = keys.size();
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (cmp(keys.get(mid), e) <= 0) lo = mid + 1; else hi = mid;
        }
        return lo;
    }

    private int minKeys() {
        return maxKeys / 2;
    }

    // ---------------------------------------------------------------- insert

    /** Adds {@code key -> rid}. Returns false if that exact pair already exists. */
    public boolean insert(Object key, RecordId rid) {
        Object k = Values.coerce(key, keyType);
        if (k == null) throw new SqlException("NULL keys are not indexed");
        if (keyType == DataType.VARCHAR && ((String) k).getBytes(StandardCharsets.UTF_8).length > MAX_VARCHAR_KEY_BYTES) {
            throw new SqlException("Indexed VARCHAR value exceeds " + MAX_VARCHAR_KEY_BYTES + " bytes");
        }
        Entry e = new Entry(k, rid);
        inserted = false;
        Split s = insertRec(root, e);
        if (s != null) {
            Node newRoot = new Node(allocate(), false);
            newRoot.keys.add(s.key());
            newRoot.children.add(root);
            newRoot.children.add(s.rightId());
            save(newRoot);
            root = newRoot.id;
            height++;
        }
        if (inserted) size++;
        saveMeta();
        return inserted;
    }

    private Split insertRec(int pageId, Entry e) {
        Node n = load(pageId);
        if (n.leaf) {
            int pos = lowerBound(n.keys, e);
            if (pos < n.keys.size() && cmp(n.keys.get(pos), e) == 0) return null;
            inserted = true;
            n.keys.add(pos, e);
            if (n.keys.size() <= maxKeys) {
                save(n);
                return null;
            }
            int mid = n.keys.size() / 2;
            Node right = new Node(allocate(), true);
            right.keys = new ArrayList<>(n.keys.subList(mid, n.keys.size()));
            n.keys.subList(mid, n.keys.size()).clear();
            right.next = n.next;
            n.next = right.id;
            save(n);
            save(right);
            return new Split(right.keys.get(0), right.id);
        }
        int ci = upperBound(n.keys, e);
        Split s = insertRec(n.children.get(ci), e);
        if (s == null) return null;
        n.keys.add(ci, s.key());
        n.children.add(ci + 1, s.rightId());
        if (n.keys.size() <= maxKeys) {
            save(n);
            return null;
        }
        int mid = n.keys.size() / 2;
        Entry up = n.keys.get(mid);
        Node right = new Node(allocate(), false);
        right.keys = new ArrayList<>(n.keys.subList(mid + 1, n.keys.size()));
        right.children = new ArrayList<>(n.children.subList(mid + 1, n.children.size()));
        n.keys.subList(mid, n.keys.size()).clear();
        n.children.subList(mid + 1, n.children.size()).clear();
        save(n);
        save(right);
        return new Split(up, right.id);
    }

    // ---------------------------------------------------------------- delete

    /** Removes {@code key -> rid}. Returns false if the pair was not present. */
    public boolean delete(Object key, RecordId rid) {
        Object k = Values.coerce(key, keyType);
        if (k == null) return false;
        deleted = false;
        deleteRec(root, new Entry(k, rid));
        Node r = load(root);
        if (!r.leaf && r.keys.isEmpty()) {
            int old = root;
            root = r.children.get(0);
            freePage(old);
            height--;
        }
        if (deleted) size--;
        saveMeta();
        return deleted;
    }

    /** Returns true if the node at {@code pageId} is now under-full. */
    private boolean deleteRec(int pageId, Entry e) {
        Node n = load(pageId);
        if (n.leaf) {
            int pos = lowerBound(n.keys, e);
            if (pos >= n.keys.size() || cmp(n.keys.get(pos), e) != 0) return false;
            n.keys.remove(pos);
            deleted = true;
            save(n);
            return n.keys.size() < minKeys();
        }
        int ci = upperBound(n.keys, e);
        if (!deleteRec(n.children.get(ci), e)) return false;
        rebalance(n, ci);
        return n.keys.size() < minKeys();
    }

    private void rebalance(Node n, int ci) {
        Node c = load(n.children.get(ci));
        Node left = ci > 0 ? load(n.children.get(ci - 1)) : null;
        Node right = ci < n.children.size() - 1 ? load(n.children.get(ci + 1)) : null;
        int min = minKeys();

        if (left != null && left.keys.size() > min) {
            if (c.leaf) {
                c.keys.add(0, left.keys.remove(left.keys.size() - 1));
                n.keys.set(ci - 1, c.keys.get(0));
            } else {
                c.keys.add(0, n.keys.get(ci - 1));
                c.children.add(0, left.children.remove(left.children.size() - 1));
                n.keys.set(ci - 1, left.keys.remove(left.keys.size() - 1));
            }
            save(left);
            save(c);
            save(n);
            return;
        }
        if (right != null && right.keys.size() > min) {
            if (c.leaf) {
                c.keys.add(right.keys.remove(0));
                n.keys.set(ci, right.keys.get(0));
            } else {
                c.keys.add(n.keys.get(ci));
                c.children.add(right.children.remove(0));
                n.keys.set(ci, right.keys.remove(0));
            }
            save(right);
            save(c);
            save(n);
            return;
        }
        if (left != null) merge(left, c, n, ci - 1);
        else merge(c, right, n, ci);
    }

    /** Absorbs {@code r} into {@code l}; {@code sep} is the parent key index between them. */
    private void merge(Node l, Node r, Node parent, int sep) {
        if (l.leaf) {
            l.keys.addAll(r.keys);
            l.next = r.next;
        } else {
            l.keys.add(parent.keys.get(sep));
            l.keys.addAll(r.keys);
            l.children.addAll(r.children);
        }
        parent.keys.remove(sep);
        parent.children.remove(sep + 1);
        save(l);
        save(parent);
        freePage(r.id);
    }

    // ---------------------------------------------------------------- search

    private int findLeaf(Entry probe) {
        int id = root;
        while (true) {
            Node n = load(id);
            if (n.leaf) return id;
            id = n.children.get(upperBound(n.keys, probe));
        }
    }

    private int leftmostLeaf() {
        int id = root;
        while (true) {
            Node n = load(id);
            if (n.leaf) return id;
            id = n.children.get(0);
        }
    }

    public List<RecordId> lookup(Object key) {
        List<RecordId> out = new ArrayList<>();
        Iterator<Entry> it = range(key, true, key, true);
        while (it.hasNext()) out.add(it.next().rid());
        return out;
    }

    public boolean containsKey(Object key) {
        return range(key, true, key, true).hasNext();
    }

    /**
     * Lazily scans entries with {@code lo <= key <= hi}. A null bound means unbounded. The iterator
     * does not pin pages, but it must not be used across modifications of the tree.
     */
    public Iterator<Entry> range(Object lo, boolean loInclusive, Object hi, boolean hiInclusive) {
        int start = lo == null ? leftmostLeaf() : findLeaf(new Entry(lo, RecordId.MIN));
        return new Iterator<>() {
            private Node cur = load(start);
            private int idx = 0;
            private Entry nextEntry;
            private boolean ready;

            private void advance() {
                nextEntry = null;
                while (cur != null) {
                    if (idx >= cur.keys.size()) {
                        cur = cur.next == 0 ? null : load(cur.next);
                        idx = 0;
                        continue;
                    }
                    Entry e = cur.keys.get(idx++);
                    if (lo != null) {
                        int c = Values.compare(e.key(), lo);
                        if (c < 0 || (c == 0 && !loInclusive)) continue;
                    }
                    if (hi != null) {
                        int c = Values.compare(e.key(), hi);
                        if (c > 0 || (c == 0 && !hiInclusive)) {
                            cur = null;
                            return;
                        }
                    }
                    nextEntry = e;
                    return;
                }
            }

            @Override
            public boolean hasNext() {
                if (!ready) {
                    advance();
                    ready = true;
                }
                return nextEntry != null;
            }

            @Override
            public Entry next() {
                if (!hasNext()) throw new NoSuchElementException();
                ready = false;
                return nextEntry;
            }
        };
    }

    public Iterator<Entry> scanAll() {
        return range(null, true, null, true);
    }

    // ---------------------------------------------------------------- statistics

    public long size() { return size; }
    public int height() { return height; }
    public int maxKeys() { return maxKeys; }
    public DataType keyType() { return keyType; }

    public Object minKey() {
        Node n = load(leftmostLeaf());
        return n.keys.isEmpty() ? null : n.keys.get(0).key();
    }

    public Object maxKey() {
        int id = root;
        while (true) {
            Node n = load(id);
            if (n.leaf) return n.keys.isEmpty() ? null : n.keys.get(n.keys.size() - 1).key();
            id = n.children.get(n.children.size() - 1);
        }
    }

    /** Number of distinct keys, computed by walking the leaf chain. */
    public long countDistinctKeys() {
        long distinct = 0;
        Object prev = null;
        boolean first = true;
        Iterator<Entry> it = scanAll();
        while (it.hasNext()) {
            Object k = it.next().key();
            if (first || Values.compare(prev, k) != 0) distinct++;
            prev = k;
            first = false;
        }
        return distinct;
    }

    /**
     * Validates every structural invariant (ordering, bounds, uniform depth, fill factor, leaf chain,
     * entry count). Intended for tests. Returns the number of entries found.
     */
    public long checkInvariants() {
        long[] leafCount = {0};
        int[] leafDepth = {-1};
        checkNode(root, null, null, 1, true, leafCount, leafDepth);
        if (leafDepth[0] != height) throw new IllegalStateException("height " + height + " != leaf depth " + leafDepth[0]);
        if (leafCount[0] != size) throw new IllegalStateException("size " + size + " != counted " + leafCount[0]);
        // leaf chain must visit entries in strictly increasing order
        Entry prev = null;
        long chained = 0;
        Iterator<Entry> it = scanAll();
        while (it.hasNext()) {
            Entry e = it.next();
            if (prev != null && cmp(prev, e) >= 0) throw new IllegalStateException("leaf chain out of order at " + e);
            prev = e;
            chained++;
        }
        if (chained != size) throw new IllegalStateException("leaf chain has " + chained + " entries, expected " + size);
        return chained;
    }

    private void checkNode(int id, Entry lo, Entry hi, int depth, boolean isRoot, long[] leafCount, int[] leafDepth) {
        Node n = load(id);
        for (int i = 0; i < n.keys.size(); i++) {
            Entry k = n.keys.get(i);
            if (i > 0 && cmp(n.keys.get(i - 1), k) >= 0) throw new IllegalStateException("keys out of order in page " + id);
            if (lo != null && cmp(k, lo) < 0) throw new IllegalStateException("key below lower bound in page " + id);
            if (hi != null && cmp(k, hi) >= 0 && n.leaf) throw new IllegalStateException("key above upper bound in page " + id);
            if (hi != null && cmp(k, hi) > 0) throw new IllegalStateException("separator above upper bound in page " + id);
        }
        if (n.keys.size() > maxKeys) throw new IllegalStateException("page " + id + " over-full");
        if (!isRoot && n.keys.size() < minKeys()) throw new IllegalStateException("page " + id + " under-full: " + n.keys.size());
        if (n.leaf) {
            if (leafDepth[0] == -1) leafDepth[0] = depth;
            else if (leafDepth[0] != depth) throw new IllegalStateException("leaves at different depths");
            leafCount[0] += n.keys.size();
            return;
        }
        if (n.children.size() != n.keys.size() + 1) throw new IllegalStateException("bad child count in page " + id);
        for (int i = 0; i < n.children.size(); i++) {
            Entry cl = i == 0 ? lo : n.keys.get(i - 1);
            Entry ch = i == n.keys.size() ? hi : n.keys.get(i);
            checkNode(n.children.get(i), cl, ch, depth + 1, false, leafCount, leafDepth);
        }
    }

    public void close() {
        saveMeta();
        pool.closeFile(fileId);
    }
}
