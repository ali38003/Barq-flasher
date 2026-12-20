package com.ali.flasher;

import java.io.DataInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** ECMA-167 optical UDF, one physical partition and 2048-byte logical blocks. */
final class Udf {
    private static final int BLOCK = 2048;
    private final Iso9660.Source src;
    private final List<Iso9660.Entry> entries = new ArrayList<>();
    private final Set<Long> directories = new HashSet<>();
    private long base, blocks;
    private long cached = -1;
    private byte[] cache;
    private int descriptors;
    private long directoryBytes;

    private Udf(Iso9660.Source src) { this.src = src; }

    static boolean present(Iso9660.Source src) throws IOException {
        if (src.size() >= 0 && src.size() <= 16L * BLOCK) return false;
        byte[] vrs = Iso9660.readAt(src, 16L * BLOCK, 48 * BLOCK);
        if (vrs == null) return false;
        boolean extended = false;
        for (int i = 1; i + 5 <= vrs.length; i += BLOCK) {
            String id = new String(vrs, i, 5, "US-ASCII");
            if (id.equals("BEA01")) extended = true;
            if (id.equals("NSR02") || id.equals("NSR03")) return true;
            if (id.equals("TEA01")) break;
        }
        check(!extended, "incomplete volume recognition sequence");
        return false;
    }

    private static void check(boolean ok, String reason) throws IOException {
        if (!ok) throw new IOException("UDF: " + reason);
    }

    private static int u16(byte[] b, int i) {
        return (b[i] & 255) | (b[i+1] & 255) << 8;
    }

    private static long u32(byte[] b, int i) {
        return u16(b, i) | (long)u16(b, i+2) << 16;
    }

    private static int tag(byte[] b, int length, long location) throws IOException {
        int sum = 0;
        for (int i = 0; i < 16; i++) if (i != 4) sum += b[i] & 255;
        int end = u16(b, 10) + 16;
        check((sum & 255) == (b[4] & 255) && end <= length &&
                (location < 0 || u32(b, 12) == location), "bad descriptor tag");
        int crc = 0;
        for (int i = 16; i < end; i++) {
            crc ^= (b[i] & 255) << 8;
            for (int j = 0; j < 8; j++)
                crc = ((crc << 1) ^ ((crc & 32768) == 0 ? 0 : 0x1021)) & 65535;
        }
        check(crc == u16(b, 8), "descriptor CRC mismatch");
        return u16(b, 0);
    }

    private byte[] sector(long lba) throws IOException {
        if (cache == null || lba < cached || lba - cached >= cache.length / BLOCK) {
            cache = Iso9660.readAt(src, lba * BLOCK, 16 * BLOCK);
            cached = lba;
        }
        check(cache != null && (lba - cached + 1) * BLOCK <= cache.length, "truncated block");
        byte[] b = new byte[BLOCK];
        System.arraycopy(cache, (int)(lba - cached) * BLOCK, b, 0, BLOCK);
        return b;
    }

    private long physical(long logical, long len) throws IOException {
        check(logical < blocks && len <= (blocks - logical) * BLOCK, "extent outside partition");
        return base + logical;
    }

    private static long icb(byte[] b, int off) throws IOException {
        long len = u32(b, off);
        check(len >= BLOCK && len < 0x40000000L && u16(b, off + 8) == 0,
                "invalid or foreign partition reference");
        return u32(b, off + 4);
    }

    static List<Iso9660.Entry> list(Iso9660.Source src) throws IOException {
        Udf udf = new Udf(src);
        udf.readVolume();
        return udf.entries;
    }

    private void readVolume() throws IOException {
        byte[] anchor = sector(256);
        check(tag(anchor, BLOCK, 256) == 2, "missing anchor");
        long start = u32(anchor, 20), size = u32(anchor, 16);
        check(size > 0 && size % BLOCK == 0 && size <= 1024 * BLOCK, "invalid descriptor sequence");
        byte[] partition = null, volume = null;
        for (int i = 0; i < size / BLOCK; i++) {
            byte[] b = sector(start + i);
            int type = tag(b, BLOCK, start + i);
            if (type == 8) break;
            if (type == 5) {
                check(partition == null, "multiple partitions");
                partition = b;
            } else if (type == 6) {
                check(volume == null, "multiple logical volumes");
                volume = b;
            } else check(type == 1 || type == 4 || type == 7, "unsupported volume descriptor");
        }
        check(partition != null && volume != null, "missing volume descriptors");
        check(u32(volume, 212) == BLOCK && u32(volume, 264) == 6 && u32(volume, 268) == 1
                && volume[440] == 1 && volume[441] == 6 && u16(volume, 444) == u16(partition, 22),
                "requires a single physical partition map with 2048-byte blocks");
        base = u32(partition, 188);
        blocks = u32(partition, 192);
        check(blocks > 0 && (src.size() < 0 || (base + blocks) * BLOCK <= src.size()),
                "truncated partition");
        long fs = icb(volume, 248);
        byte[] fsd = sector(physical(fs, BLOCK));
        check(tag(fsd, BLOCK, fs) == 256 && u32(fsd, 448) == 0, "unsupported file set");
        visit(icb(fsd, 400), "", true, 0);
    }

    private void visit(long logical, String path, boolean dir, int depth) throws IOException {
        check(depth <= 32 && path.length() <= 4096 && entries.size() < 100000, "tree too large");
        if (dir) check(directories.add(logical), "directory cycle or alias");
        long block = physical(logical, BLOCK);
        byte[] fe = sector(block);
        int type = tag(fe, BLOCK, logical);
        check((type == 261 || type == 266) && fe[27] == (dir ? 4 : 5)
                && u16(fe, 20) == 4, "unsupported file entry: " + path);
        Iso9660.Entry e = new Iso9660.Entry();
        e.path = path;
        e.dir = dir;
        e.size = u32(fe, 56) | u32(fe, 60) << 32;
        check(e.size >= 0 && e.size <= blocks * BLOCK, "invalid file size");
        int fixed = type == 261 ? 176 : 216;
        long attrs = u32(fe, fixed - 8), ads = u32(fe, fixed - 4);
        check(fixed + attrs + ads <= BLOCK, "invalid file entry dimensions");
        int off = fixed + (int)attrs, mode = u16(fe, 34) & 7;
        if (mode == 3) {
            check(e.size == ads, "bad embedded data");
            e.extent = block;
            e.embeddedOffset = off;
        } else {
            check(mode == 0 || mode == 1, "unsupported allocation mode");
            int stride = mode == 0 ? 8 : 16;
            check(ads % stride == 0, "short allocation descriptor");
            long remaining = e.size;
            for (int i = off; i < off + ads; i += stride) {
                long length = u32(fe, i);
                if (length == 0 && remaining == 0) continue;
                check(++descriptors <= 300000 && length > 0 && length < 0x40000000L
                        && remaining > 0 && (mode == 0 || u16(fe, i + 8) == 0),
                        "unsupported sparse, indirect or invalid allocation");
                long lba = physical(u32(fe, i + 4), length);
                if (e.parts == null) {
                    e.parts = new ArrayList<>();
                    e.extent = lba;
                }
                long used = Math.min(length, remaining);
                e.parts.add(new long[]{lba, used});
                remaining -= used;
            }
            check(remaining == 0, "incomplete allocation: " + path);
        }
        if (!path.isEmpty()) entries.add(e);
        if (dir) directory(e, depth);
    }

    private void directory(Iso9660.Entry e, int depth) throws IOException {
        directoryBytes += e.size;
        check(e.size >= 38 && directoryBytes <= 64L * 1024 * 1024, "invalid directory size");
        byte[] fid = new byte[BLOCK];
        try (DataInputStream in = new DataInputStream(Iso9660.openEntry(src, e))) {
            long left = e.size;
            while (left != 0) {
                check(left >= 38, "truncated directory");
                in.readFully(fid, 0, 38);
                int names = fid[19] & 255;
                int off = 38 + u16(fid, 36);
                int length = (off + names + 3) & ~3;
                check(length <= left && length <= BLOCK, "invalid file identifier length");
                in.readFully(fid, 38, length - 38);
                left -= length;
                check(tag(fid, length, -1) == 257, "missing file identifier");
                if ((fid[18] & 12) != 0) continue; // deleted or parent
                check(names > 1 && (fid[off] == 8 || (fid[off] == 16 && names % 2 == 1)),
                        "invalid compressed Unicode");
                String name = new String(fid, off + 1, names - 1,
                        fid[off] == 8 ? "ISO-8859-1" : "UTF-16BE");
                check(!name.equals(".") && !name.equals("..") && name.indexOf('/') < 0 &&
                        name.indexOf('\\') < 0 && name.indexOf(0) < 0, "invalid filename");
                visit(icb(fid, 20), e.path.isEmpty() ? name : e.path + "/" + name,
                        (fid[18] & 2) != 0, depth + 1);
            }
        }
    }
}
