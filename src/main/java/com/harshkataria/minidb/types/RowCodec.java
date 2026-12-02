package com.harshkataria.minidb.types;

import com.harshkataria.minidb.SqlException;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

/**
 * Binary row format: {@code [null bitmap][value]*}. NULL columns occupy no value bytes.
 * INT=4, BIGINT=8, DOUBLE=8, BOOLEAN=1, VARCHAR=2-byte length + UTF-8 bytes.
 */
public final class RowCodec {
    /** Largest encoded row that fits in a 4 KiB slotted page. */
    public static final int MAX_ROW_BYTES = 4000;

    private RowCodec() {}

    public static byte[] encode(Object[] row, Column[] cols) {
        int n = cols.length;
        int bitmap = (n + 7) / 8;
        byte[][] strings = new byte[n][];
        int size = bitmap;
        for (int i = 0; i < n; i++) {
            Object v = row[i];
            if (v == null) continue;
            switch (cols[i].type()) {
                case INT: size += 4; break;
                case BIGINT:
                case DOUBLE: size += 8; break;
                case BOOLEAN: size += 1; break;
                case VARCHAR:
                    strings[i] = ((String) v).getBytes(StandardCharsets.UTF_8);
                    size += 2 + strings[i].length;
                    break;
                default: throw new IllegalStateException();
            }
        }
        if (size > MAX_ROW_BYTES) {
            throw new SqlException("Row too large: " + size + " bytes (max " + MAX_ROW_BYTES + ")");
        }
        ByteBuffer b = ByteBuffer.allocate(size);
        for (int i = 0; i < n; i++) {
            if (row[i] == null) {
                int pos = i >> 3;
                b.put(pos, (byte) (b.get(pos) | (1 << (i & 7))));
            }
        }
        b.position(bitmap);
        for (int i = 0; i < n; i++) {
            Object v = row[i];
            if (v == null) continue;
            switch (cols[i].type()) {
                case INT: b.putInt((Integer) v); break;
                case BIGINT: b.putLong((Long) v); break;
                case DOUBLE: b.putDouble((Double) v); break;
                case BOOLEAN: b.put((byte) ((Boolean) v ? 1 : 0)); break;
                case VARCHAR: b.putShort((short) strings[i].length); b.put(strings[i]); break;
                default: throw new IllegalStateException();
            }
        }
        return b.array();
    }

    public static Object[] decode(byte[] data, Column[] cols) {
        int n = cols.length;
        int bitmap = (n + 7) / 8;
        ByteBuffer b = ByteBuffer.wrap(data);
        b.position(bitmap);
        Object[] row = new Object[n];
        for (int i = 0; i < n; i++) {
            if ((data[i >> 3] & (1 << (i & 7))) != 0) continue;
            switch (cols[i].type()) {
                case INT: row[i] = b.getInt(); break;
                case BIGINT: row[i] = b.getLong(); break;
                case DOUBLE: row[i] = b.getDouble(); break;
                case BOOLEAN: row[i] = b.get() != 0; break;
                case VARCHAR: {
                    int len = b.getShort() & 0xFFFF;
                    row[i] = new String(data, b.position(), len, StandardCharsets.UTF_8);
                    b.position(b.position() + len);
                    break;
                }
                default: throw new IllegalStateException();
            }
        }
        return row;
    }
}
