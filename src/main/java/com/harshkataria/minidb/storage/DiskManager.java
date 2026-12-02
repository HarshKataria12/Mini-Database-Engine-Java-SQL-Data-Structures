package com.harshkataria.minidb.storage;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/** Raw page I/O for one file. Pages beyond end-of-file read back as zeros. */
public final class DiskManager implements AutoCloseable {
    public static final int PAGE_SIZE = 4096;

    private final Path path;
    private final FileChannel channel;
    private int numPages;

    public DiskManager(Path path) {
        this.path = path;
        try {
            this.channel = FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE);
            this.numPages = (int) ((channel.size() + PAGE_SIZE - 1) / PAGE_SIZE);
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot open " + path, e);
        }
    }

    public Path path() {
        return path;
    }

    public synchronized int numPages() {
        return numPages;
    }

    /** Reserves a new page number. The file grows when the page is first written. */
    public synchronized int allocate() {
        return numPages++;
    }

    /** Makes sure pages up to and including {@code pageNo} exist (used by redo). */
    public synchronized void ensure(int pageNo) {
        if (pageNo >= numPages) numPages = pageNo + 1;
    }

    public synchronized void read(int pageNo, byte[] buf) {
        try {
            ByteBuffer bb = ByteBuffer.wrap(buf);
            long pos = (long) pageNo * PAGE_SIZE;
            while (bb.hasRemaining()) {
                int n = channel.read(bb, pos + bb.position());
                if (n < 0) break;
            }
            while (bb.hasRemaining()) bb.put((byte) 0);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public synchronized void write(int pageNo, byte[] buf) {
        try {
            ByteBuffer bb = ByteBuffer.wrap(buf);
            long pos = (long) pageNo * PAGE_SIZE;
            while (bb.hasRemaining()) {
                channel.write(bb, pos + bb.position());
            }
            if (pageNo >= numPages) numPages = pageNo + 1;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public synchronized void sync() {
        try {
            channel.force(true);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public synchronized void close() {
        try {
            channel.close();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
