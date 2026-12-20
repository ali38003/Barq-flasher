package com.ali.flasher;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.*;

/**
 * Split a standard, non-solid MSWIM v1.13 at resource boundaries.
 * Compressed resources remain byte-for-byte intact. Each part has a local
 * lookup table, the original XML and a common new archive identifier.
 */
final class WimSplit {
    private static final int HEADER = 208, RECORD = 50;
    private static final long MASK = 0x00ffffffffffffffL;
    private static final long LIMIT = 4094L * 1024 * 1024;

    static List<Iso9660.Entry> prepare(Iso9660.Source source, List<Iso9660.Entry> entries)
            throws IOException {
        List<Iso9660.Entry> result = new ArrayList<>();
        for (Iso9660.Entry e : entries) {
            if (!e.dir && e.size > 0xffffffffL && "sources/install.wim".equalsIgnoreCase(e.path))
                result.addAll(split(source, e, LIMIT));
            else result.add(e);
        }
        return result;
    }

    private static void require(boolean ok, String why) throws IOException {
        if (!ok) throw new IOException("install.wim: " + why);
    }

    private static ByteBuffer read(Iso9660.Source src, Iso9660.Entry e, long offset, int size)
            throws IOException {
        require(offset >= 0 && offset <= e.size - size, "invalid range");
        byte[] b = new byte[size];
        try (DataInputStream in = new DataInputStream(Iso9660.openAt(src, e, offset))) {
            in.readFully(b);
        }
        return ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN);
    }

    private static long length(ByteBuffer b, int pos) { return b.getLong(pos) & MASK; }
    private static long offset(ByteBuffer b, int pos) { return b.getLong(pos + 8); }

    // All ranges have already been checked against the source length.
    private static boolean disjoint(long start, long size, ByteBuffer h, int descriptor) {
        long other = offset(h, descriptor);
        return start + size <= other || other + length(h, descriptor) <= start;
    }

    static List<Part> split(Iso9660.Source src, Iso9660.Entry e, long limit) throws IOException {
        ByteBuffer h = read(src, e, 0, HEADER);
        require(h.getLong(0) == 0x0000004d4957534dL && h.getInt(8) == HEADER &&
                h.getInt(12) == 0x10d00, "unsupported WIM version");
        require(h.getShort(40) == 1 && h.getShort(42) == 1 &&
                (h.getInt(16) & 0x20000078) == 0, "spanned, unfinished or unsupported WIM");
        long bytes = length(h, 48), xml = length(h, 72);
        require(bytes > 0 && bytes % RECORD == 0 && bytes <= 20000000 &&
                bytes == h.getLong(64) && (h.get(55) & ~2) == 0, "unsupported lookup table");
        require(xml > 0 && xml <= 8L * 1024 * 1024 && xml == h.getLong(88)
                && (h.get(79) & ~2) == 0 && offset(h, 72) >= HEADER &&
                offset(h, 72) <= e.size - xml, "invalid XML range");
        require(offset(h, 48) >= HEADER && limit <= 0xffffffffL, "invalid table range");
        ByteBuffer table = read(src, e, offset(h, 48), (int) bytes);
        require(disjoint(offset(h, 48), bytes, h, 72), "overlapping XML and lookup table");
        List<Integer> order = new ArrayList<>();
        int images = 0;
        for (int pos = 0; pos < bytes; pos += RECORD) {
            int flags = table.get(pos + 7) & 255;
            long start = offset(table, pos), n = length(table, pos);
            require((flags & ~6) == 0 && table.getShort(pos + 24) == 1,
                    "solid or nonstandard resource");
            require(start >= HEADER && n > 0 && start <= e.size - n, "invalid resource range");
            long original = table.getLong(pos + 16);
            require(original > 0 && ((flags & 4) != 0 || original == n),
                    "invalid uncompressed resource length");
            require(disjoint(start, n, h, 48) && disjoint(start, n, h, 72),
                    "resource overlaps XML or lookup table");
            if ((flags & 2) != 0) images++;
            order.add(pos);
        }
        require(images > 0 && images == h.getInt(44), "missing image metadata");
        // Preserve image order and group the rest by source offset for sequential I/O.
        Collections.sort(order, new Comparator<Integer>() {
            public int compare(Integer a, Integer b) {
                boolean ma = (table.get(a+7) & 2) != 0, mb = (table.get(b+7) & 2) != 0;
                if (ma != mb) return ma ? -1 : 1;
                return ma ? Integer.compare(a, b) : Long.compare(offset(table,a), offset(table,b));
            }
        });
        byte[] id = new byte[16];
        new java.security.SecureRandom().nextBytes(id);
        h.position(24);
        h.put(id);
        h.putInt(16, h.getInt(16) | 8);
        Arrays.fill(h.array(), 96, 148, (byte) 0); // no boot index or stale integrity table
        List<Part> parts = new ArrayList<>();
        int first = 0;
        while (first < order.size()) {
            long size = HEADER + xml;
            int end = first;
            while (end < order.size()) {
                long extra = RECORD + length(table, order.get(end));
                if (extra > limit - size) break;
                size += extra;
                end++;
            }
            require(end > first && end >= images && parts.size() < 65535,
                    "resource or metadata too large for FAT32");
            parts.add(new Part(e, h, table, order, first, end, size, parts.size() + 1));
            first = end;
        }
        for (Part p : parts) p.header.putShort(42, (short)parts.size());
        return parts;
    }

    static final class Part extends Iso9660.Entry {
        private final Iso9660.Entry original;
        private final ByteBuffer header;
        private final byte[] records;
        private final long[] starts;
        private final long xmlStart;

        Part(Iso9660.Entry original, ByteBuffer h, ByteBuffer table, List<Integer> order,
                int first, int end, long bytes, int number) {
            this.original = original;
            path = original.path.substring(0, original.path.lastIndexOf('/') + 1)
                    + "install" + (number == 1 ? "" : number) + ".swm";
            size = bytes;
            header = ByteBuffer.wrap(h.array().clone()).order(ByteOrder.LITTLE_ENDIAN);
            header.putShort(40, (short)number);
            xmlStart = offset(h, 72);
            starts = new long[end-first];
            records = new byte[starts.length * RECORD];
            ByteBuffer local = ByteBuffer.wrap(records).order(ByteOrder.LITTLE_ENDIAN);
            long dest = HEADER;
            for (int i = 0; i < starts.length; i++) {
                int src = order.get(first+i), out = i * RECORD;
                System.arraycopy(table.array(), src, records, out, RECORD);
                starts[i] = offset(table, src);
                local.putLong(out+8, dest);
                local.putShort(out+24, (short)number);
                dest += length(table, src);
            }
            header.putLong(48, (2L << 56) | records.length);
            header.putLong(56, dest);
            header.putLong(64, records.length);
            header.putLong(80, dest + records.length);
        }

        InputStream open(final Iso9660.Source src) {
            return new InputStream() {
                final ByteBuffer lookup = ByteBuffer.wrap(records).order(ByteOrder.LITTLE_ENDIAN);
                final byte[] one = new byte[1];
                InputStream stream = new ByteArrayInputStream(header.array());
                long left = HEADER;
                int next;
                private boolean advance() throws IOException {
                    stream.close();
                    if (next < starts.length) {
                        long start = starts[next];
                        left = length(lookup, RECORD * next++);
                        while (next < starts.length && starts[next] == start + left)
                            left += length(lookup, RECORD * next++);
                        stream = Iso9660.openAt(src, original, start);
                    } else if (next == starts.length) {
                        next++;
                        stream = new ByteArrayInputStream(records);
                        left = records.length;
                    } else if (next == starts.length + 1) {
                        next++;
                        stream = Iso9660.openAt(src, original, xmlStart);
                        left = length(header, 72);
                    } else return false;
                    return true;
                }
                public int read() throws IOException {
                    return read(one,0,1) < 0 ? -1 : one[0] & 255;
                }
                public int read(byte[] buf, int off, int len) throws IOException {
                    if (len == 0) return 0;
                    if (left == 0 && !advance()) return -1;
                    int n = stream.read(buf, off, (int)Math.min(left, len));
                    if (n <= 0) throw new EOFException("truncated WIM resource");
                    left -= n;
                    return n;
                }
                public void close() throws IOException { stream.close(); }
            };
        }
    }
}
