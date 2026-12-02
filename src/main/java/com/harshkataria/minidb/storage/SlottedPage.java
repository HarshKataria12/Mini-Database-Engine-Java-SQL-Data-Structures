package com.harshkataria.minidb.storage;

import static com.harshkataria.minidb.storage.DiskManager.PAGE_SIZE;

/**
 * Slotted-page layout operating directly on a page's byte array.
 *
 * <pre>
 * [numSlots:2][dataBytes:2][pageLsn:8] [slot0:(offset:2,len:2)] [slot1] ... free ... [records grow down]
 * </pre>
 *
 * {@code dataBytes} counts the bytes used by the record area (including garbage left by deletes) so an
 * all-zero page is a valid empty page. A slot with length 0 is empty. Deleting never moves other
 * records, so record ids stay stable; the page compacts lazily when it needs contiguous space.
 */
public final class SlottedPage {
    public static final int HEADER = 12;
    public static final int SLOT = 4;
    public static final int MAX_RECORD = PAGE_SIZE - HEADER - SLOT;

    private SlottedPage() {}

    private static int u16(byte[] p, int i) {
        return ((p[i] & 0xFF) << 8) | (p[i + 1] & 0xFF);
    }

    private static void put16(byte[] p, int i, int v) {
        p[i] = (byte) (v >>> 8);
        p[i + 1] = (byte) v;
    }

    public static int numSlots(byte[] p) { return u16(p, 0); }
    private static int dataBytes(byte[] p) { return u16(p, 2); }

    public static long lsn(byte[] p) {
        long v = 0;
        for (int i = 0; i < 8; i++) v = (v << 8) | (p[4 + i] & 0xFF);
        return v;
    }

    public static void setLsn(byte[] p, long lsn) {
        for (int i = 7; i >= 0; i--) {
            p[4 + i] = (byte) lsn;
            lsn >>>= 8;
        }
    }

    private static int slotOff(byte[] p, int s) { return u16(p, HEADER + s * SLOT); }
    private static int slotLen(byte[] p, int s) { return u16(p, HEADER + s * SLOT + 2); }

    private static void setSlot(byte[] p, int s, int off, int len) {
        put16(p, HEADER + s * SLOT, off);
        put16(p, HEADER + s * SLOT + 2, len);
    }

    public static boolean isLive(byte[] p, int slot) {
        return slot >= 0 && slot < numSlots(p) && slotLen(p, slot) > 0;
    }

    private static int liveBytes(byte[] p) {
        int sum = 0;
        for (int s = 0, n = numSlots(p); s < n; s++) sum += slotLen(p, s);
        return sum;
    }

    /** Bytes available for records if the page were compacted (ignores slot-directory growth). */
    public static int totalFree(byte[] p) {
        return PAGE_SIZE - HEADER - numSlots(p) * SLOT - liveBytes(p);
    }

    private static int contiguousFree(byte[] p) {
        return PAGE_SIZE - dataBytes(p) - (HEADER + numSlots(p) * SLOT);
    }

    /** Inserts into the first free slot (or a new one). Returns the slot, or -1 if the page is full. */
    public static int insert(byte[] p, byte[] rec) {
        int n = numSlots(p);
        int slot = -1;
        for (int s = 0; s < n; s++) {
            if (slotLen(p, s) == 0) { slot = s; break; }
        }
        int need = rec.length + (slot < 0 ? SLOT : 0);
        if (totalFree(p) < need) return -1;
        if (contiguousFree(p) < need) compact(p);
        if (slot < 0) {
            slot = n;
            setSlot(p, slot, 0, 0);
            put16(p, 0, n + 1);
        }
        place(p, slot, rec);
        return slot;
    }

    /** Puts {@code rec} into exactly {@code slot}, growing the directory if needed (redo/undo). */
    public static void putAt(byte[] p, int slot, byte[] rec) {
        if (isLive(p, slot)) delete(p, slot);
        int n = numSlots(p);
        int extra = Math.max(0, slot + 1 - n);
        int need = rec.length + extra * SLOT;
        if (totalFree(p) < need) throw new IllegalStateException("page full while restoring slot " + slot);
        if (contiguousFree(p) < need) compact(p);
        for (int s = n; s <= slot; s++) setSlot(p, s, 0, 0);
        if (extra > 0) put16(p, 0, slot + 1);
        place(p, slot, rec);
    }

    private static void place(byte[] p, int slot, byte[] rec) {
        int off = PAGE_SIZE - dataBytes(p) - rec.length;
        System.arraycopy(rec, 0, p, off, rec.length);
        setSlot(p, slot, off, rec.length);
        put16(p, 2, dataBytes(p) + rec.length);
    }

    public static byte[] get(byte[] p, int slot) {
        if (!isLive(p, slot)) return null;
        int off = slotOff(p, slot), len = slotLen(p, slot);
        byte[] out = new byte[len];
        System.arraycopy(p, off, out, 0, len);
        return out;
    }

    public static boolean delete(byte[] p, int slot) {
        if (!isLive(p, slot)) return false;
        setSlot(p, slot, 0, 0);
        return true;
    }

    private static void compact(byte[] p) {
        int n = numSlots(p);
        byte[][] recs = new byte[n][];
        for (int s = 0; s < n; s++) recs[s] = get(p, s);
        put16(p, 2, 0);
        for (int s = 0; s < n; s++) {
            if (recs[s] != null) place(p, s, recs[s]);
        }
    }
}
