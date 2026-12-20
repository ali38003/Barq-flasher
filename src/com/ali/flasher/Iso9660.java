package com.ali.flasher;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

/** ISO9660, Joliet and optical UDF reader. */
public class Iso9660 {
    public interface Source {
        InputStream open() throws IOException;
        long size();
        String name();
    }

    public static class Entry {
        public String path;
        public long size;
        public long extent; // 2048-byte sector
        public boolean dir;
        List<long[]> parts;
        int embeddedOffset;
    }

    private static final int SECTOR = 2048;

    public static boolean isIso(Source src) {
        try {
            byte[] sec = readAt(src, 16L * SECTOR, SECTOR);
            return sec != null && sec.length >= 6 && sec[1] == 'C' && sec[2] == 'D' && sec[3] == '0'
                    && sec[4] == '0' && sec[5] == '1' || Udf.present(src);
        } catch (IOException e) {
            return false;
        }
    }

    /** UDF takes priority: a bridge may expose only a README via ISO9660. */
    public static List<Entry> list(Source src) throws IOException {
        if (Udf.present(src)) return Udf.list(src);
        byte[] rootRecord = null;
        boolean joliet = false;
        for (int s = 16; s < 32; s++) {
            byte[] sec = readAt(src, (long) s * SECTOR, SECTOR);
            if (sec == null || sec.length != SECTOR || sec[1] != 'C' || sec[2] != 'D'
                    || sec[3] != '0' || sec[4] != '0' || sec[5] != '1') break;
            int type = sec[0] & 0xFF;
            if (type == 255) break;
            if (type == 1 && rootRecord == null) {
                rootRecord = slice(sec, 156, 34);
            } else if (type == 2) {
                // Supplementary: check Joliet escape sequences at offset 88
                if ((sec[88] == 0x25 && sec[89] == 0x2F)
                        && (sec[90] == 0x40 || sec[90] == 0x43 || sec[90] == 0x45)) {
                    rootRecord = slice(sec, 156, 34);
                    joliet = true;
                }
            }
        }
        if (rootRecord == null) throw new IOException("not an ISO9660 image");
        List<Entry> out = new ArrayList<Entry>();
        long rootExtent = le32(rootRecord, 2);
        long rootSize = le32(rootRecord, 10);
        walk(src, rootExtent, rootSize, "", joliet, out, 0);
        return out;
    }

    private static void walk(Source src, long extent, long size, String prefix,
                             boolean joliet, List<Entry> out, int depth) throws IOException {
        if (depth > 32 || size > 64L * 1024 * 1024 || size == 0)
            throw new IOException("unsupported ISO directory: " + prefix);
        byte[] data = readAt(src, extent * SECTOR, (int) size);
        if (data == null || data.length != size) throw new IOException("truncated ISO directory");
        Entry pending = null;
        int pos = 0;
        while (pos < data.length) {
            int recLen = data[pos] & 0xFF;
            if (recLen == 0) {
                // skip to next sector boundary
                pos = ((pos / SECTOR) + 1) * SECTOR;
                continue;
            }
            if (recLen < 34 || pos + recLen > data.length || recLen > SECTOR - pos % SECTOR)
                throw new IOException("invalid ISO record");
            long ext = le32(data, pos + 2);
            long sz = le32(data, pos + 10);
            int flags = data[pos + 25] & 0xFF;
            int nameLen = data[pos + 32] & 0xFF;
            if (nameLen == 0 || nameLen + 33 > recLen || (joliet && nameLen > 1 && nameLen % 2 != 0))
                throw new IOException("invalid ISO filename");
            String name;
            if (nameLen == 1 && data[pos + 33] == 0) name = ".";
            else if (nameLen == 1 && data[pos + 33] == 1) name = "..";
            else if (joliet) {
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i + 1 < nameLen; i += 2)
                    sb.append((char) (((data[pos + 33 + i] & 0xFF) << 8)
                            | (data[pos + 33 + i + 1] & 0xFF)));
                name = sb.toString();
            } else {
                name = new String(data, pos + 33, nameLen, "ISO-8859-1");
            }
            pos += recLen;
            if (name.equals(".") || name.equals("..")) continue;
            // strip version ;1 and trailing dot
            int semi = name.indexOf(';');
            if (semi >= 0) name = name.substring(0, semi);
            if (name.endsWith(".")) name = name.substring(0, name.length() - 1);
            if (name.isEmpty() || name.equals(".") || name.equals("..") || name.indexOf('/') >= 0
                    || name.indexOf('\\') >= 0 || name.indexOf(0) >= 0)
                throw new IOException("invalid ISO path");
            if (sz > 0 && src.size() >= 0 && ext * SECTOR + sz > src.size())
                throw new IOException("truncated ISO extent: " + name);
            Entry e = new Entry();
            e.path = prefix.isEmpty() ? name : prefix + "/" + name;
            e.size = sz;
            e.extent = ext;
            e.dir = (flags & 2) != 0;
            boolean more = (flags & 0x80) != 0;
            if (more && (e.dir || sz == 0 || sz % SECTOR != 0))
                throw new IOException("invalid ISO extent: " + e.path);
            if (pending != null) {
                if (e.dir || !e.path.equals(pending.path) || pending.parts.size() >= 65536)
                    throw new IOException("broken ISO extent chain: " + pending.path);
                pending.parts.add(new long[] {ext, sz});
                pending.size += sz;
                if (!more) pending = null;
                continue;
            }
            if (more) {
                pending = e;
                e.parts = new ArrayList<>();
                e.parts.add(new long[] {ext, sz});
            }
            if (out.size() >= 250000) throw new IOException("too many ISO records");
            out.add(e);
            if (e.dir) walk(src, ext, sz, e.path, joliet, out, depth + 1);
        }
        if (pending != null) throw new IOException("missing final ISO extent: " + pending.path);
    }

    public static InputStream openEntry(final Source src, final Entry e) throws IOException {
        return openAt(src, e, 0);
    }

    static InputStream openAt(final Source src, Entry e, long offset) throws IOException {
        if (offset < 0 || offset > e.size) throw new IOException("invalid ISO offset");
        if (e.parts == null) return openPart(src, e.extent * SECTOR + e.embeddedOffset + offset, e.size - offset);
        final long start = offset;
        return new InputStream() {
            long skip = start;
            int next;
            InputStream current;
            final byte[] one = new byte[1];
            public int read() throws IOException {
                return read(one, 0, 1) < 0 ? -1 : one[0] & 255;
            }
            public int read(byte[] b, int off, int len) throws IOException {
                if (len == 0) return 0;
                while (true) {
                    if (current == null) {
                        if (next == e.parts.size()) return -1;
                        long[] part = e.parts.get(next++);
                        if (skip >= part[1]) { skip -= part[1]; continue; }
                        current = openPart(src, part[0] * SECTOR + skip, part[1] - skip);
                        skip = 0;
                    }
                    int n = current.read(b, off, len);
                    if (n >= 0) return n;
                    current.close();
                    current = null;
                }
            }
            public void close() throws IOException {
                next = e.parts.size();
                if (current != null) current.close();
                current = null;
            }
        };
    }

    private static InputStream openPart(Source src, long offset, long length) throws IOException {
        InputStream in = src.open();
        try { skipFully(in, offset); }
        catch (IOException error) { in.close(); throw error; }
        return new FilterInputStream(in) {
            private long remaining = length;
            @Override public int read() throws IOException {
                if (remaining <= 0) return -1;
                int r = super.read();
                if (r < 0) throw new IOException("truncated ISO file");
                remaining--;
                return r;
            }
            @Override public int read(byte[] b, int off, int len) throws IOException {
                if (remaining <= 0) return -1;
                int r = super.read(b, off, (int) Math.min(len, remaining));
                if (r < 0) throw new IOException("truncated ISO file");
                remaining -= r;
                return r;
            }
        };
    }

    static byte[] readAt(Source src, long offset, int len) throws IOException {
        InputStream in = src.open();
        try {
            skipFully(in, offset);
            byte[] buf = new byte[len];
            int got = 0;
            while (got < len) {
                int r = in.read(buf, got, len - got);
                if (r < 0) return got == 0 ? null : slice(buf, 0, got);
                got += r;
            }
            return buf;
        } finally {
            in.close();
        }
    }

    static void skipFully(InputStream in, long n) throws IOException {
        long left = n;
        byte[] tmp = null;
        while (left > 0) {
            long s = in.skip(left);
            if (s <= 0) {
                if (tmp == null) tmp = new byte[65536];
                int r = in.read(tmp, 0, (int) Math.min(tmp.length, left));
                if (r < 0) throw new IOException("unexpected EOF while seeking");
                s = r;
            }
            left -= s;
        }
    }

    private static byte[] slice(byte[] b, int off, int len) {
        byte[] out = new byte[len];
        System.arraycopy(b, off, out, 0, Math.min(len, b.length - off));
        return out;
    }

    private static long le32(byte[] b, int o) {
        return (b[o] & 0xFFL) | ((b[o + 1] & 0xFFL) << 8)
                | ((b[o + 2] & 0xFFL) << 16) | ((b[o + 3] & 0xFFL) << 24);
    }
}
