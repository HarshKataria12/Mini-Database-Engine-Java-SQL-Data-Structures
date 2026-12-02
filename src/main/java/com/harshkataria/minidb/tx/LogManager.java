package com.harshkataria.minidb.tx;

import com.harshkataria.minidb.storage.RecordId;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.CRC32;

/**
 * Append-only write-ahead log. Each record is framed as {@code [length:4][crc32:4][payload]} so a
 * torn tail (crash mid-write) is detected and ignored on recovery. An LSN is the byte offset of the
 * record plus a base value stored in the file header. Truncating the log (after a checkpoint) advances the
 * base, so LSNs keep increasing forever; this matters because data pages remember the LSN of the last change
 * applied to them, and redo compares against it.
 */
public final class LogManager implements AutoCloseable {
    private static final byte[] MAGIC = "MDBWAL02".getBytes(StandardCharsets.US_ASCII);
    private static final int HEADER_LEN = MAGIC.length + 8;

    private final FileChannel channel;
    private ByteBuffer buffer = ByteBuffer.allocate(1 << 16);
    private long flushedSize;
    private long base;
    private final boolean syncOnCommit;

    public LogManager(Path file, boolean syncOnCommit) {
        this.syncOnCommit = syncOnCommit;
        try {
            channel = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE);
            if (channel.size() < HEADER_LEN) {
                channel.truncate(0);
                base = 0;
                writeHeader();
            } else {
                ByteBuffer h = ByteBuffer.allocate(HEADER_LEN);
                channel.read(h, 0);
                h.flip();
                byte[] magic = new byte[MAGIC.length];
                h.get(magic);
                if (!java.util.Arrays.equals(magic, MAGIC)) throw new IllegalStateException("Unrecognised write-ahead log format");
                base = h.getLong();
            }
            flushedSize = channel.size();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private void writeHeader() throws IOException {
        ByteBuffer h = ByteBuffer.allocate(HEADER_LEN);
        h.put(MAGIC).putLong(base).flip();
        channel.write(h, 0);
    }

    /** Appends a record to the in-memory tail and returns its LSN. */
    public synchronized long append(LogRecord r) {
        byte[] payload = encode(r);
        int need = 8 + payload.length;
        if (buffer.remaining() < need) {
            ByteBuffer bigger = ByteBuffer.allocate(Math.max(buffer.capacity() * 2, buffer.position() + need));
            buffer.flip();
            bigger.put(buffer);
            buffer = bigger;
        }
        long lsn = base + flushedSize + buffer.position();
        CRC32 crc = new CRC32();
        crc.update(payload);
        buffer.putInt(payload.length).putInt((int) crc.getValue()).put(payload);
        r.lsn = lsn;
        return lsn;
    }

    /** Writes buffered records to the file (no fsync). */
    public synchronized void flush() {
        if (buffer.position() == 0) return;
        try {
            buffer.flip();
            while (buffer.hasRemaining()) {
                flushedSize += channel.write(buffer, flushedSize);
            }
            buffer.clear();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Durability point for a commit: flush the tail and fsync. */
    public synchronized void flushAndSync() {
        flush();
        if (!syncOnCommit) return;
        try {
            channel.force(false);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public synchronized long sizeBytes() {
        return flushedSize + buffer.position();
    }

    /** True if the log holds at least one record. */
    public synchronized boolean hasRecords() {
        return sizeBytes() > HEADER_LEN;
    }

    /** Discards the whole log (called after a checkpoint made all changes durable in the data files). */
    public synchronized void truncate() {
        try {
            flush();
            base += flushedSize;
            channel.truncate(HEADER_LEN);
            writeHeader();
            flushedSize = HEADER_LEN;
            channel.force(false);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Reads every valid record, stopping at the first corrupt or incomplete one. */
    public synchronized List<LogRecord> readAll() {
        flush();
        List<LogRecord> out = new ArrayList<>();
        try {
            long size = channel.size();
            ByteBuffer all = ByteBuffer.allocate((int) size);
            channel.read(all, 0);
            all.flip();
            all.position(HEADER_LEN);
            while (all.remaining() >= 8) {
                int start = all.position();
                int len = all.getInt();
                int crcStored = all.getInt();
                if (len < 0 || len > all.remaining()) break;
                byte[] payload = new byte[len];
                all.get(payload);
                CRC32 crc = new CRC32();
                crc.update(payload);
                if ((int) crc.getValue() != crcStored) break;
                LogRecord r = decode(payload);
                r.lsn = base + start;
                out.add(r);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return out;
    }

    private static byte[] encode(LogRecord r) {
        byte[] table = r.table.getBytes(StandardCharsets.UTF_8);
        int dataLen = r.data == null ? 0 : r.data.length;
        ByteBuffer b = ByteBuffer.allocate(1 + 8 + 8 + 2 + table.length + 4 + 4 + 4 + dataLen);
        b.put((byte) r.type.ordinal()).putLong(r.txnId).putLong(r.undoneLsn);
        b.putShort((short) table.length).put(table);
        b.putInt(r.rid.page()).putInt(r.rid.slot());
        b.putInt(r.data == null ? -1 : dataLen);
        if (r.data != null) b.put(r.data);
        return b.array();
    }

    private static LogRecord decode(byte[] payload) {
        ByteBuffer b = ByteBuffer.wrap(payload);
        LogRecord.Type type = LogRecord.Type.values()[b.get()];
        long txn = b.getLong();
        long undone = b.getLong();
        byte[] tb = new byte[b.getShort()];
        b.get(tb);
        RecordId rid = new RecordId(b.getInt(), b.getInt());
        int dl = b.getInt();
        byte[] data = null;
        if (dl >= 0) {
            data = new byte[dl];
            b.get(data);
        }
        return new LogRecord(type, txn, new String(tb, StandardCharsets.UTF_8), rid, data, undone);
    }

    @Override
    public synchronized void close() {
        try {
            flush();
            channel.close();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Closes the file without flushing the in-memory tail: simulates a process crash. */
    public synchronized void abandon() {
        try {
            channel.close();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
