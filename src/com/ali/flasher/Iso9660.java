package com.ali.flasher;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

/** Minimal ISO9660 + Joliet reader (enough to extract Windows/Linux installer ISOs). */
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
    }

    private static final int SECTOR = 2048;

    public static boolean isIso(Source src) {
        try {
            byte[] sec = readAt(src, 16L * SECTOR, SECTOR);
            return sec != null && sec[1] == 'C' && sec[2] == 'D' && sec[3] == '0'
                    && sec[4] == '0' && sec[5] == '1';
        } catch (IOException e) {
            return false;
        }
    }

    /** List all entries recursively. Prefers Joliet names when present. */
    public static List<Entry> list(Source src) throws IOException {
        byte[] rootRecord = null;
        boolean joliet = false;
        for (int s = 16; s < 32; s++) {
            byte[] sec = readAt(src, (long) s * SECTOR, SECTOR);
            if (sec == null || sec[1] != 'C' || sec[2] != 'D') break;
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
        if (depth > 16) return;
        byte[] data = readAt(src, extent * SECTOR, (int) Math.min(size, 64L * 1024 * 1024));
        if (data == null) return;
        int pos = 0;
        while (pos < data.length) {
            int recLen = data[pos] & 0xFF;
            if (recLen == 0) {
                // skip to next sector boundary
                pos = ((pos / SECTOR) + 1) * SECTOR;
                continue;
            }
            if (pos + recLen > data.length) break;
            long ext = le32(data, pos + 2);
            long sz = le32(data, pos + 10);
            int flags = data[pos + 25] & 0xFF;
            int nameLen = data[pos + 32] & 0xFF;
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
            if (name.isEmpty()) continue;
            Entry e = new Entry();
            e.path = prefix.isEmpty() ? name : prefix + "/" + name;
            e.size = sz;
            e.extent = ext;
            e.dir = (flags & 2) != 0;
            out.add(e);
            if (e.dir) walk(src, ext, sz, e.path, joliet, out, depth + 1);
        }
    }

    public static InputStream openEntry(final Source src, final Entry e) throws IOException {
        InputStream in = src.open();
        skipFully(in, e.extent * SECTOR);
        return new FilterInputStream(in) {
            private long remaining = e.size;
            @Override public int read() throws IOException {
                if (remaining <= 0) return -1;
                int r = super.read();
                if (r >= 0) remaining--;
                return r;
            }
            @Override public int read(byte[] b, int off, int len) throws IOException {
                if (remaining <= 0) return -1;
                int r = super.read(b, off, (int) Math.min(len, remaining));
                if (r > 0) remaining -= r;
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
        byte[] tmp = new byte[65536];
        while (left > 0) {
            long s = in.skip(left);
            if (s <= 0) {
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
