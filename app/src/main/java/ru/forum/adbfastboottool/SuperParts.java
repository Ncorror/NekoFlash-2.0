package ru.forum.adbfastboottool;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.*;
import java.util.regex.*;

/** Index independent fastboot sparse fragments, then stream one sparse image.
 * No expanded copy, no concatenation of the per-file DONT_CARE ranges. */
final class SuperParts {
    private static final Pattern NAME = Pattern.compile(
            "(super[.]img(?:[.]|[._]sparsechunk[.]))([0-9]+)", Pattern.CASE_INSENSITIVE);
    private static final int RAW = 0xcac1, FILL = 0xcac2, SKIP = 0xcac3;
    private static final String INVALID = "invalid super set";
    private static final String MISSING = "numbered super part";
    private static final int LIMIT = 262144;

    static boolean matches(String name) { return NAME.matcher(name).matches(); }
    private static void require(boolean ok) throws IOException {
        if (!ok) throw new IOException(INVALID);
    }
    private static ByteBuffer buffer(int length) {
        return ByteBuffer.allocate(length).order(ByteOrder.LITTLE_ENDIAN);
    }
    private static long unsigned(int n) { return n & 0xffffffffL; }

    private static final class Chunk {
        final File file;
        final long offset, start, end;
        final int type;
        Chunk(File file, long offset, int type, long start, long end) {
            this.file = file;
            this.offset = offset;
            this.type = type;
            this.start = start;
            this.end = end;
        }
        long bytes() { return type == RAW ? end - start : type == FILL ? 4 : 0; }
    }

    private final TreeMap<Long,Chunk> data = new TreeMap<>();
    private final List<Chunk> chunks = new ArrayList<>();
    private final Map<File,Long> stamps = new HashMap<>();
    private final Map<File,Long> lengths = new HashMap<>();
    private int block;
    private long size;
    private int inspected;
    private SuperParts() {}
    int count() { return lengths.size(); }
    long bytes() {
        long n = 0;
        for (long length : lengths.values()) n += length;
        return n;
    }

    static SuperParts scan(File selected, Runnable check) throws IOException {
        Matcher name = NAME.matcher(selected.getName());
        if (!name.matches() || !name.group(2).matches("0+")) throw new IOException(MISSING);
        File parent = selected.getCanonicalFile().getParentFile();
        File[] files = parent == null ? null : parent.listFiles();
        if (files == null) throw new IOException(MISSING);
        TreeMap<Integer,File> parts = new TreeMap<>();
        for (File file : files) {
            check.run();
            Matcher other = NAME.matcher(file.getName());
            if (!other.matches() || !other.group(1).equalsIgnoreCase(name.group(1))) continue;
            require(other.group(2).length() <= 6 && file.isFile() && file.equals(file.getCanonicalFile()));
            int index = Integer.parseInt(other.group(2));
            require(parts.put(index, file) == null && index < 4096);
        }
        if (parts.size() < 2 || parts.lastKey() != parts.size() - 1 ||
                !selected.getCanonicalFile().equals(parts.get(0))) throw new IOException(MISSING);
        SuperParts result = new SuperParts();
        for (File file : parts.values()) result.index(file, check);
        long end = 0;
        for (Chunk chunk : result.data.values()) {
            require(chunk.start >= end);
            if (chunk.start > end) result.chunks.add(new Chunk(null,0,SKIP,end,chunk.start));
            result.chunks.add(chunk);
            end = chunk.end;
        }
        if (end < result.size) result.chunks.add(new Chunk(null,0,SKIP,end,result.size));
        result.verifyCoverage(check);
        return result;
    }

    private void index(File file, Runnable check) throws IOException {
        check.run();
        stamps.put(file, file.lastModified());
        try (RandomAccessFile in = new RandomAccessFile(file,"r")) {
            lengths.put(file, in.length());
            ByteBuffer h = buffer(28);
            in.readFully(h.array());
            require(h.getInt(0) == 0xed26ff3a && h.getShort(4) == 1);
            int header = h.getShort(8) & 65535, extra = h.getShort(10) & 65535;
            int width = h.getInt(12);
            long blocks = unsigned(h.getInt(16));
            int count = h.getInt(20);
            require(header >= 28 && extra >= 12 && width > 0 && width % 4 == 0 &&
                    blocks > 0 && count > 0 && count <= LIMIT - inspected);
            // Do not discard per-fragment checksums when rebuilding a different stream.
            require(h.getInt(24) == 0);
            inspected += count;
            if (block == 0) { block = width; size = blocks * block; }
            require(block == width && size == blocks * width);
            long pos = 0, at = header;
            int before = data.size();
            ByteBuffer c = buffer(12);
            for (int i = 0; i < count; i++) {
                check.run();
                in.seek(at);
                in.readFully(c.array());
                int type = c.getShort(0) & 65535;
                long n = unsigned(c.getInt(4)), length = unsigned(c.getInt(8));
                require((type == RAW || type == FILL || type == SKIP) && n > 0 &&
                        n <= (size - pos) / block && length <= in.length() - at);
                Chunk chunk = new Chunk(file, at + extra, type, pos, pos + n * block);
                require(length == extra + chunk.bytes());
                if (type != SKIP) require(data.put(pos, chunk) == null);
                pos = chunk.end;
                at += length;
            }
            require(pos == size && at == in.length() && data.size() > before);
        }
    }

    // Only metadata is read here. Native lpunpack also validates LP hashes on extraction.
    private void covered(long start, long length, ByteBuffer dst, Runnable check) throws IOException {
        require(start >= 0 && length > 0 && length <= size - start);
        while (length > 0) {
            check.run();
            Map.Entry<Long,Chunk> entry = data.floorEntry(start);
            if (entry == null || entry.getValue().end <= start) throw new IOException(MISSING);
            Chunk c = entry.getValue();
            long n = Math.min(length, c.end - start);
            if (dst != null) {
                try (RandomAccessFile in = new RandomAccessFile(c.file,"r")) {
                    if (c.type == RAW) {
                        in.seek(c.offset + start - c.start);
                        in.readFully(dst.array(),dst.position(),(int)n);
                        dst.position(dst.position() + (int)n);
                    } else {
                        in.seek(c.offset);
                        byte[] word = new byte[4];
                        in.readFully(word);
                        for (int k = 0; k < n; k++) dst.put(word[(int)(start - c.start + k) & 3]);
                    }
                }
            }
            start += n;
            length -= n;
        }
    }

    private void verifyCoverage(Runnable check) throws IOException {
        ByteBuffer h = buffer(128);
        covered(12288,128,h,check);
        require(h.getInt(0) == 0x414c5030);
        int header = h.getInt(8), bytes = h.getInt(44);
        int offset = h.getInt(92), count = h.getInt(96), stride = h.getInt(100);
        require(header >= 128 && header <= 1048576 && bytes > 0 && bytes <= 16777216 &&
                offset >= 0 && count > 0 && count <= LIMIT && stride >= 24 &&
                offset + (long)count * stride <= bytes);
        ByteBuffer table = buffer(bytes);
        covered(12288L + header, bytes, table, check);
        int linear = 0;
        for (int i = 0; i < count; i++) {
            int p = offset + i * stride;
            int type = table.getInt(p + 8);
            if (type == 1) continue;
            require(type == 0 && table.getInt(p + 20) == 0);
            long sector = table.getLong(p + 12), n = table.getLong(p);
            require(sector >= 0 && sector < size / 512 && n > 0 && n <= size / 512);
            covered(sector * 512,n * 512,null,check);
            linear++;
        }
        require(linear > 0);
    }

    InputStream open(Runnable check) throws IOException {
        for (File f : lengths.keySet()) {
            check.run();
            require(f.length() == lengths.get(f) && f.lastModified() == stamps.get(f) &&
                    f.equals(f.getCanonicalFile()));
        }
        return new InputStream() {
            private int index;
            private byte[] header = buffer(28).putInt(0xed26ff3a).putInt(1)
                    .putShort((short)28).putShort((short)12).putInt(block)
                    .putInt((int)(size / block)).putInt(chunks.size()).putInt(0).array();
            private int cursor;
            private long remaining;
            private RandomAccessFile source;
            private boolean closed;
            @Override public int read() throws IOException {
                byte[] one = new byte[1];
                return read(one,0,1) < 0 ? -1 : one[0] & 255;
            }
            @Override public synchronized int read(byte[] b, int off, int len) throws IOException {
                if (len == 0) return 0;
                check.run();
                if (closed) throw new IOException("input read error");
                if (cursor == header.length && remaining == 0) {
                    if (source != null) { source.close(); source = null; }
                    if (index == chunks.size()) return -1;
                    Chunk c = chunks.get(index++);
                    remaining = c.bytes();
                    header = buffer(12).putInt(c.type).putInt((int)((c.end - c.start)/block))
                            .putInt((int)(12 + remaining)).array();
                    cursor = 0;
                    if (remaining > 0) {
                        source = new RandomAccessFile(c.file,"r");
                        source.seek(c.offset);
                    }
                }
                if (cursor < header.length) {
                    int n = Math.min(len,header.length - cursor);
                    System.arraycopy(header,cursor,b,off,n);
                    cursor += n;
                    return n;
                }
                int n = source.read(b,off,(int)Math.min(remaining,len));
                if (n < 0) throw new EOFException(INVALID);
                remaining -= n;
                return n;
            }
            @Override public synchronized void close() throws IOException {
                closed = true;
                if (source != null) source.close();
            }
        };
    }
}
