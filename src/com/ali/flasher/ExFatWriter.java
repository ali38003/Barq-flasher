package com.ali.flasher;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * exFAT formatter + contiguous file writer (multi-boot data partition).
 * Files/dirs use NoFatChain with contiguous clusters, allocated sequentially.
 * Pure Java, 512-byte sectors.
 */
public class ExFatWriter {
    private final BlockIO io;
    private final long base;        // partition start sector
    private final long partSectors;
    private final String label;
    private final int bps = 512;
    private final int spc;
    private final long fatOffset, fatLength, heapOffset, clusters, clusterBytes;
    private final long bitmapFirst, bitmapBytes, bitmapClusters;
    private final byte[] upcase;
    private final long upcaseFirst, upcaseClusters, rootFirst;
    private long nextCluster;
    private final byte[] bitmap;
    private final Dir root = new Dir("");
    private final Map<String, Dir> dirs = new LinkedHashMap<String, Dir>();

    static class Dir {
        final String name;
        long firstCluster;
        final List<byte[]> entries = new ArrayList<byte[]>();
        Dir(String n) { name = n; }
    }

    public ExFatWriter(BlockIO io, long base, long partSectors, String label)
            throws IOException {
        this(io, base, partSectors, label, 0);
    }

    /** clusterKb 0 = auto (4KiB small / 64KiB large); otherwise 4/8/16/32/64. */
    public ExFatWriter(BlockIO io, long base, long partSectors, String label,
                       int clusterKb) throws IOException {
        this.io = io; this.base = base; this.partSectors = partSectors;
        this.label = label == null ? "Ventoy" : label;
        long sizeGB = partSectors * 512L / (1024L * 1024 * 1024);
        spc = clusterKb > 0 ? Math.max(1, clusterKb * 1024 / 512)
                : sizeGB <= 4 ? 8 : 128; // 4KiB / 64KiB clusters
        fatOffset = 128;
        long fl = 1, ho = 0, cl = 0;
        for (int i = 0; i < 16; i++) {
            ho = fatOffset + fl;
            long rem = ho % spc;
            if (rem != 0) ho += spc - rem;
            cl = (partSectors - ho) / spc;
            long need = ((cl + 2) * 4 + bps - 1) / bps;
            if (need == fl) break;
            fl = need;
        }
        fatLength = fl; heapOffset = ho; clusters = cl;
        clusterBytes = (long) spc * bps;
        bitmapBytes = (clusters + 7) / 8;
        bitmapClusters = Math.max(1, (bitmapBytes + clusterBytes - 1) / clusterBytes);
        upcase = buildUpcase();
        upcaseClusters = (upcase.length + clusterBytes - 1) / clusterBytes;
        bitmapFirst = 2;
        upcaseFirst = bitmapFirst + bitmapClusters;
        rootFirst = upcaseFirst + upcaseClusters;
        root.firstCluster = rootFirst;
        nextCluster = rootFirst + 1;
        bitmap = new byte[(int) bitmapBytes];
        for (long c = 2; c < nextCluster; c++) mark(c);
        dirs.put("", root);
    }

    private void mark(long cluster) {
        long i = cluster - 2;
        bitmap[(int) (i / 8)] |= (byte) (1 << (i % 8));
    }

    private long alloc(long bytes) throws IOException {
        long n = Math.max(1, (bytes + clusterBytes - 1) / clusterBytes);
        if (nextCluster + n - 2 > clusters) throw new IOException("drive full (exFAT)");
        long first = nextCluster;
        for (long c = first; c < first + n; c++) mark(c);
        nextCluster += n;
        return first;
    }

    private long clusterLba(long clus) {
        return base + heapOffset + (clus - 2) * spc;
    }

    /** Ensure a directory by path ("efi/boot" nests properly). */
    public Dir ensureDir(String name) throws IOException {
        String path = name == null ? "" : name.replace('\\', '/');
        while (path.startsWith("/")) path = path.substring(1);
        while (path.endsWith("/")) path = path.substring(0, path.length() - 1);
        if (path.isEmpty()) return root;
        Dir d = dirs.get(path);
        if (d != null) return d;
        int slash = path.lastIndexOf('/');
        Dir parent = slash < 0 ? root : ensureDir(path.substring(0, slash));
        String leaf = slash < 0 ? path : path.substring(slash + 1);
        d = new Dir(path);
        d.firstCluster = alloc(clusterBytes);
        dirs.put(path, d);
        parent.entries.add(entrySet(leaf, true, d.firstCluster, clusterBytes));
        return d;
    }

    /** Write a file into dir ("" = root). size must be exact. */
    public void addFile(String dirName, String name, long size, InputStream in,
                        Progress prog, long[] overall, long overallTotal) throws IOException {
        Dir d = ensureDir(dirName);
        long first = alloc(size);
        long lba = clusterLba(first);
        byte[] buf = new byte[256 * 1024];
        long done = 0;
        while (done < size) {
            int want = (int) Math.min(buf.length, size - done);
            int filled = 0;
            while (filled < want) {
                int r = in.read(buf, filled, want - filled);
                if (r < 0) throw new IOException("unexpected EOF in " + name);
                filled += r;
            }
            int padded = filled;
            if (padded % bps != 0) {
                padded += bps - (padded % bps);
                for (int i = filled; i < padded; i++) buf[i] = 0;
            }
            io.write(lba, buf, 0, padded);
            lba += padded / bps;
            done += filled;
            if (overall != null) {
                overall[0] += filled;
                if (prog != null) {
                    if (prog.isCancelled()) throw new IOException("cancelled");
                    prog.onProgress("multi|" + name, overall[0], overallTotal);
                }
            }
        }
        // zero the tail of the last cluster beyond the padded sector
        long allocBytes = ((size + clusterBytes - 1) / clusterBytes) * clusterBytes;
        long writtenPadded = ((size + bps - 1) / bps) * bps;
        if (allocBytes > writtenPadded) {
            byte[] zero = new byte[256 * 1024];
            long remain = allocBytes - writtenPadded;
            while (remain > 0) {
                int chunk = (int) Math.min(zero.length, remain);
                io.write(lba, zero, 0, chunk);
                lba += chunk / bps;
                remain -= chunk;
            }
        }
        d.entries.add(entrySet(name, false, first, size));
    }

    public void addBytes(String dirName, String name, byte[] data) throws IOException {
        addFile(dirName, name, data.length, new java.io.ByteArrayInputStream(data), null, null, 0);
    }

    private byte[] entrySet(String name, boolean dir, long firstCluster, long size) {
        int nameEntries = (name.length() + 14) / 15;
        int secondaries = 1 + nameEntries;
        byte[] set = new byte[(1 + secondaries) * 32];
        int ts = exfatTime();
        set[0] = (byte) 0x85;
        set[1] = (byte) secondaries;
        // checksum at 2..3 filled later
        Fat32.p16(set, 4, dir ? 0x10 : 0x20);
        Fat32.p32(set, 8, ts); Fat32.p32(set, 12, ts); Fat32.p32(set, 16, ts);
        int o = 32;
        set[o] = (byte) 0xC0;
        set[o + 1] = 0x03; // allocation possible + NoFatChain
        set[o + 3] = (byte) name.length();
        Fat32.p16(set, o + 4, nameHash(name));
        Fat32.p64(set, o + 8, size);            // valid data length
        Fat32.p32(set, o + 20, firstCluster);
        Fat32.p64(set, o + 24, size);           // data length
        for (int i = 0; i < nameEntries; i++) {
            int no = 64 + i * 32;
            set[no] = (byte) 0xC1;
            for (int j = 0; j < 15; j++) {
                int idx = i * 15 + j;
                if (idx < name.length()) Fat32.p16(set, no + 2 + j * 2, name.charAt(idx));
            }
        }
        int sum = 0;
        for (int i = 0; i < set.length; i++) {
            if (i == 2 || i == 3) continue;
            sum = ((sum << 15) | (sum >>> 1)) + (set[i] & 0xFF);
            sum &= 0xFFFF;
        }
        Fat32.p16(set, 2, sum);
        return set;
    }

    private int nameHash(String name) {
        int hash = 0;
        for (int i = 0; i < name.length(); i++) {
            int c = upcaseChar(name.charAt(i));
            hash = ((hash << 15) | (hash >>> 1)) + (c & 0xFF);
            hash &= 0xFFFF;
            hash = ((hash << 15) | (hash >>> 1)) + ((c >> 8) & 0xFF);
            hash &= 0xFFFF;
        }
        return hash;
    }

    private int upcaseChar(int c) {
        if (c >= 'a' && c <= 'z') return c - 32;
        if (c >= 0xE0 && c <= 0xFE && c != 0xF7) return c - 32;
        return c;
    }

    private int exfatTime() {
        Calendar c = Calendar.getInstance();
        int year = Math.max(1980, c.get(Calendar.YEAR)) - 1980;
        return (year << 25) | ((c.get(Calendar.MONTH) + 1) << 21)
                | (c.get(Calendar.DAY_OF_MONTH) << 16)
                | (c.get(Calendar.HOUR_OF_DAY) << 11)
                | (c.get(Calendar.MINUTE) << 5)
                | (c.get(Calendar.SECOND) / 2);
    }

    /** Write bitmap, upcase, directories, FAT and boot regions. Call last. */
    public void finish() throws IOException {
        // subdirectories
        for (Dir d : dirs.values()) {
            if (d == root) continue;
            byte[] buf = new byte[(int) clusterBytes];
            int o = 0;
            for (byte[] e : d.entries) {
                if (o + e.length > buf.length)
                    throw new IOException("too many entries in one exFAT directory");
                System.arraycopy(e, 0, buf, o, e.length); o += e.length;
            }
            writeAll(clusterLba(d.firstCluster), buf);
        }
        // root directory
        byte[] rootBuf = new byte[(int) clusterBytes];
        String lbl = label.length() > 11 ? label.substring(0, 11) : label;
        rootBuf[0] = (byte) 0x83;
        rootBuf[1] = (byte) lbl.length();
        for (int i = 0; i < lbl.length(); i++) Fat32.p16(rootBuf, 2 + i * 2, lbl.charAt(i));
        rootBuf[32] = (byte) 0x81;
        Fat32.p32(rootBuf, 32 + 20, bitmapFirst);
        Fat32.p64(rootBuf, 32 + 24, bitmapBytes);
        rootBuf[64] = (byte) 0x82;
        Fat32.p32(rootBuf, 64 + 4, ExFat.checksum(upcase, upcase.length));
        Fat32.p32(rootBuf, 64 + 20, upcaseFirst);
        Fat32.p64(rootBuf, 64 + 24, upcase.length);
        int o = 96;
        for (byte[] e : root.entries) {
            if (o + e.length > rootBuf.length)
                throw new IOException("too many entries in exFAT root directory");
            System.arraycopy(e, 0, rootBuf, o, e.length); o += e.length;
        }
        writeAll(clusterLba(rootFirst), rootBuf);
        // bitmap + upcase
        byte[] bm = new byte[(int) (bitmapClusters * clusterBytes)];
        System.arraycopy(bitmap, 0, bm, 0, bitmap.length);
        writeAll(clusterLba(bitmapFirst), bm);
        byte[] up = new byte[(int) (upcaseClusters * clusterBytes)];
        System.arraycopy(upcase, 0, up, 0, upcase.length);
        writeAll(clusterLba(upcaseFirst), up);
        // FAT (chains only for bitmap/upcase/root; files are NoFatChain)
        byte[] fat = new byte[(int) Math.min(fatLength * bps, 64L * 1024 * 1024)];
        Fat32.p32(fat, 0, 0xFFFFFFF8L);
        Fat32.p32(fat, 4, 0xFFFFFFFFL);
        chain(fat, bitmapFirst, bitmapClusters);
        chain(fat, upcaseFirst, upcaseClusters);
        chain(fat, rootFirst, 1);
        writeAll(base + fatOffset, fat);
        // boot region main + backup
        byte[] bootRegion = new byte[12 * bps];
        bootRegion[0] = (byte) 0xEB; bootRegion[1] = 0x76; bootRegion[2] = (byte) 0x90;
        Fat32.pStr(bootRegion, 3, "EXFAT   ", 8);
        Fat32.p64(bootRegion, 64, base);
        Fat32.p64(bootRegion, 72, partSectors);
        Fat32.p32(bootRegion, 80, fatOffset);
        Fat32.p32(bootRegion, 84, fatLength);
        Fat32.p32(bootRegion, 88, heapOffset);
        Fat32.p32(bootRegion, 92, clusters);
        Fat32.p32(bootRegion, 96, rootFirst);
        Fat32.p32(bootRegion, 100, (int) (System.currentTimeMillis() & 0xFFFFFFFFL));
        Fat32.p16(bootRegion, 104, 0x0100);
        bootRegion[108] = 9;
        bootRegion[109] = (byte) Integer.numberOfTrailingZeros(spc);
        bootRegion[110] = 1;
        bootRegion[111] = (byte) 0x80;
        long used = nextCluster - 2;
        bootRegion[112] = (byte) Math.min(100, used * 100 / Math.max(1, clusters));
        bootRegion[510] = 0x55; bootRegion[511] = (byte) 0xAA;
        for (int s = 1; s <= 8; s++) {
            bootRegion[s * bps + 510] = 0x55;
            bootRegion[s * bps + 511] = (byte) 0xAA;
        }
        int csum = bootChecksum(bootRegion);
        for (int i = 0; i < bps / 4; i++) Fat32.p32(bootRegion, 11 * bps + i * 4, csum);
        writeAll(base, bootRegion);
        writeAll(base + 12, bootRegion);
        io.sync();
    }

    private void chain(byte[] fat, long first, long count) {
        for (long i = 0; i < count; i++)
            Fat32.p32(fat, (int) ((first + i) * 4), i == count - 1 ? 0xFFFFFFFFL : first + i + 1);
    }

    private void writeAll(long lba, byte[] data) throws IOException {
        int chunk = 256 * 1024;
        for (int o = 0; o < data.length; o += chunk) {
            int n = Math.min(chunk, data.length - o);
            io.write(lba + o / bps, data, o, n);
        }
    }

    private int bootChecksum(byte[] region) {
        int sum = 0;
        for (int i = 0; i < 11 * bps; i++) {
            if (i == 106 || i == 107 || i == 112) continue;
            sum = ((sum << 31) | (sum >>> 1)) + (region[i] & 0xFF);
        }
        return sum;
    }

    private byte[] buildUpcase() {
        byte[] t = new byte[65536 * 2];
        for (int i = 0; i < 65536; i++) Fat32.p16(t, i * 2, upcaseChar(i));
        return t;
    }
}
