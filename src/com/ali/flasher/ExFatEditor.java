package com.ali.flasher;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * In-place editor for an existing exFAT partition (Ventoy data partition):
 * list / add / delete files WITHOUT reformatting. New files get contiguous
 * clusters when possible (NoFatChain), otherwise a FAT chain. Directory,
 * bitmap, FAT and boot-sector percent-used are committed after file data.
 */
public class ExFatEditor {
    public static class Entry {
        public String name;
        public boolean dir;
        public long size;
        public long firstCluster;
        public boolean noFatChain;
        int setOffset;      // byte offset of entry set inside its directory data
        int setBytes;
        Dir parent;
    }

    static class Dir {
        String name;
        long firstCluster;
        boolean noFatChain;
        long allocBytes;    // bytes allocated for directory data
        byte[] data;        // raw directory bytes (allocBytes, may grow)
        final List<Entry> entries = new ArrayList<Entry>();
        Entry selfEntry;    // entry in parent (null for root)
        boolean dirty;
    }

    private final BlockIO io;
    private final long base;          // partition start sector
    private final long partSectors;
    private final int spc;
    private final long fatOffset, fatLength, heapOffset, clusters, clusterBytes;
    private long rootFirst;
    private final byte[] bitmap;
    private long bitmapFirst, bitmapBytes;
    private byte[] fat;               // loaded lazily, only if needed
    private boolean fatDirty;
    private final Dir root = new Dir();
    private final Map<String, Dir> dirs = new LinkedHashMap<String, Dir>();

    private ExFatEditor(BlockIO io, long base, byte[] boot) throws IOException {
        this.io = io;
        this.base = base;
        partSectors = g64(boot, 72);
        fatOffset = g32(boot, 80);
        fatLength = g32(boot, 84);
        heapOffset = g32(boot, 88);
        clusters = g32(boot, 92);
        rootFirst = g32(boot, 96);
        spc = 1 << (boot[109] & 0xFF);
        clusterBytes = (long) spc * 512;
        // Root directory: find bitmap entry first (root may be FAT-chained;
        // read first cluster, bitmap entry is in it in practice).
        root.name = "";
        root.firstCluster = rootFirst;
        root.noFatChain = false;
        byte[] first = readClusters(new long[]{rootFirst});
        for (int o = 0; o + 32 <= first.length; o += 32) {
            if ((first[o] & 0xFF) == 0x81) {
                bitmapFirst = g32(first, o + 20);
                bitmapBytes = g64(first, o + 24);
            }
            if (first[o] == 0) break;
        }
        if (bitmapFirst < 2) throw new IOException("exFAT bitmap not found");
        bitmap = new byte[(int) bitmapBytes];
        readInto(bitmapFirst, bitmap);
        dirs.put("", root);
        loadDir(root, true);
    }

    /** Open partition at base if it is exFAT; else return null. */
    public static ExFatEditor open(BlockIO io, long base) throws IOException {
        byte[] boot = new byte[512];
        io.read(base, boot, 0, 512);
        String sig = new String(boot, 3, 8, "US-ASCII");
        if (!"EXFAT   ".equals(sig)) return null;
        return new ExFatEditor(io, base, boot);
    }

    public String volumeLabel() {
        for (int o = 0; o + 32 <= root.data.length; o += 32) {
            if ((root.data[o] & 0xFF) == 0x83) {
                int n = root.data[o + 1] & 0xFF;
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < n; i++) sb.append((char) g16(root.data, o + 2 + i * 2));
                return sb.toString();
            }
            if (root.data[o] == 0) break;
        }
        return "";
    }

    public long freeBytes() {
        long free = 0;
        for (long c = 2; c < clusters + 2; c++) if (!used(c)) free++;
        return free * clusterBytes;
    }

    public long partitionBytes() { return partSectors * 512L; }

    // ---------- directory loading ----------
    private void loadDir(Dir d, boolean isRoot) throws IOException {
        long[] chain = chainOf(d.firstCluster, d.noFatChain,
                isRoot ? -1 : d.allocBytes);
        d.data = readClusters(chain);
        d.allocBytes = d.data.length;
        d.entries.clear();
        int o = 0;
        while (o + 32 <= d.data.length) {
            int type = d.data[o] & 0xFF;
            if (type == 0) break;
            if (type == 0x85) {
                int secondaries = d.data[o + 1] & 0xFF;
                int setBytes = (1 + secondaries) * 32;
                if (o + setBytes > d.data.length) break;
                Entry e = parseEntry(d, o, setBytes);
                if (e != null) d.entries.add(e);
                o += setBytes;
            } else {
                o += 32;
            }
        }
    }

    private Entry parseEntry(Dir parent, int o, int setBytes) {
        Entry e = new Entry();
        e.parent = parent;
        e.setOffset = o;
        e.setBytes = setBytes;
        e.dir = (g16(parent.data, o + 4) & 0x10) != 0;
        StringBuilder name = new StringBuilder();
        for (int s = 1; s * 32 < setBytes; s++) {
            int so = o + s * 32;
            int t = parent.data[so] & 0xFF;
            if (t == 0xC0) {
                e.noFatChain = (parent.data[so + 1] & 0x02) != 0;
                e.size = g64(parent.data, so + 24);
                e.firstCluster = g32(parent.data, so + 20);
            } else if (t == 0xC1) {
                for (int j = 0; j < 15; j++) {
                    int ch = g16(parent.data, so + 2 + j * 2);
                    if (ch != 0) name.append((char) ch);
                }
            }
        }
        e.name = name.toString();
        return e.name.isEmpty() ? null : e;
    }

    private Dir dir(String name) throws IOException {
        Dir d = dirs.get(name);
        if (d != null) return d;
        for (Entry e : root.entries) {
            if (e.dir && e.name.equalsIgnoreCase(name)) {
                d = new Dir();
                d.name = e.name;
                d.firstCluster = e.firstCluster;
                d.noFatChain = e.noFatChain;
                d.allocBytes = e.size;
                d.selfEntry = e;
                dirs.put(name, d);
                loadDir(d, false);
                return d;
            }
        }
        return null;
    }

    public List<Entry> list(String dirName) throws IOException {
        Dir d = dirName.isEmpty() ? root : dir(dirName);
        return d == null ? new ArrayList<Entry>() : new ArrayList<Entry>(d.entries);
    }

    public boolean hasDir(String name) throws IOException { return dir(name) != null; }

    public Entry find(String dirName, String name) throws IOException {
        for (Entry e : list(dirName))
            if (e.name.equalsIgnoreCase(name)) return e;
        return null;
    }

    /** Read a small file fully (ventoy.json etc.), null if absent. */
    public byte[] readSmall(String dirName, String name) throws IOException {
        Entry e = find(dirName, name);
        if (e == null || e.dir || e.size > 4 * 1024 * 1024) return null;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        long remain = e.size;
        for (long cl : chainOf(e.firstCluster, e.noFatChain, e.size)) {
            byte[] buf = readClusters(new long[]{cl});
            int n = (int) Math.min(buf.length, remain);
            out.write(buf, 0, n);
            remain -= n;
            if (remain <= 0) break;
        }
        return out.toByteArray();
    }

    // ---------- allocation ----------
    private boolean used(long cluster) {
        long i = cluster - 2;
        return i >= 0 && i / 8 < bitmap.length
                && (bitmap[(int) (i / 8)] & (1 << (i % 8))) != 0;
    }

    private void setUsed(long cluster, boolean u) {
        long i = cluster - 2;
        if (u) bitmap[(int) (i / 8)] |= (byte) (1 << (i % 8));
        else bitmap[(int) (i / 8)] &= (byte) ~(1 << (i % 8));
    }

    /** Allocate n clusters: contiguous run preferred, else scattered (FAT chain). */
    private long[] allocClusters(long n) throws IOException {
        long runStart = -1, runLen = 0;
        for (long c = 2; c < clusters + 2; c++) {
            if (!used(c)) {
                if (runStart < 0) { runStart = c; runLen = 1; }
                else runLen++;
                if (runLen >= n) {
                    long[] out = new long[(int) n];
                    for (int i = 0; i < n; i++) { out[i] = runStart + i; setUsed(out[i], true); }
                    return out;
                }
            } else { runStart = -1; runLen = 0; }
        }
        // Scattered fallback.
        List<Long> got = new ArrayList<Long>();
        for (long c = 2; c < clusters + 2 && got.size() < n; c++)
            if (!used(c)) got.add(c);
        if (got.size() < n) throw new IOException(S.t(
                "لا توجد مساحة حرة كافية على الفلاشة",
                "Not enough free space on the drive"));
        long[] out = new long[got.size()];
        for (int i = 0; i < out.length; i++) { out[i] = got.get(i); setUsed(out[i], true); }
        return out;
    }

    private static boolean isContiguous(long[] chain) {
        for (int i = 1; i < chain.length; i++)
            if (chain[i] != chain[i - 1] + 1) return false;
        return true;
    }

    private byte[] fat() throws IOException {
        if (fat == null) {
            fat = new byte[(int) Math.min(fatLength * 512L, 256L * 1024 * 1024)];
            io.read(base + fatOffset, fat, 0, fat.length);
        }
        return fat;
    }

    private long[] chainOf(long first, boolean noFatChain, long sizeBytes) throws IOException {
        List<Long> out = new ArrayList<Long>();
        if (first < 2) return new long[0];
        if (noFatChain) {
            long n = Math.max(1, (Math.max(0, sizeBytes) + clusterBytes - 1) / clusterBytes);
            for (long i = 0; i < n; i++) out.add(first + i);
        } else {
            byte[] f = fat();
            long c = first;
            while (c >= 2 && c < clusters + 2 && out.size() <= clusters) {
                out.add(c);
                long next = g32(f, (int) (c * 4));
                if (next >= 0xFFFFFFF8L) break;
                c = next;
            }
        }
        long[] r = new long[out.size()];
        for (int i = 0; i < r.length; i++) r[i] = out.get(i);
        return r;
    }

    private void freeChain(Entry e) throws IOException {
        long[] chain = chainOf(e.firstCluster, e.noFatChain, e.size);
        for (long c : chain) setUsed(c, false);
        if (!e.noFatChain && chain.length > 0) {
            byte[] f = fat();
            for (long c : chain) Fat32.p32(f, (int) (c * 4), 0);
            fatDirty = true;
        }
    }

    // ---------- raw cluster IO ----------
    private long clusterLba(long cl) { return base + heapOffset + (cl - 2) * spc; }

    private byte[] readClusters(long[] chain) throws IOException {
        byte[] out = new byte[(int) (chain.length * clusterBytes)];
        for (int i = 0; i < chain.length; i++)
            io.read(clusterLba(chain[i]), out, (int) (i * clusterBytes), (int) clusterBytes);
        return out;
    }

    private void readInto(long firstCluster, byte[] dst) throws IOException {
        long done = 0;
        long cl = firstCluster;
        while (done < dst.length) {
            int n = (int) Math.min(clusterBytes, dst.length - done);
            byte[] buf = new byte[(int) clusterBytes];
            io.read(clusterLba(cl), buf, 0, buf.length);
            System.arraycopy(buf, 0, dst, (int) done, n);
            done += n;
            cl++;
        }
    }

    private void writeClusters(long[] chain, byte[] data) throws IOException {
        for (int i = 0; i < chain.length; i++) {
            int off = (int) (i * clusterBytes);
            int n = (int) Math.min(clusterBytes, data.length - off);
            if (n <= 0) break;
            if (n == clusterBytes) {
                io.write(clusterLba(chain[i]), data, off, n);
            } else {
                byte[] buf = new byte[(int) clusterBytes];
                System.arraycopy(data, off, buf, 0, n);
                io.write(clusterLba(chain[i]), buf, 0, buf.length);
            }
        }
    }

    // ---------- mutation ----------
    public Dir ensureDir(String name) throws IOException {
        Dir d = dir(name);
        if (d != null) return d;
        long[] chain = allocClusters(1);
        d = new Dir();
        d.name = name;
        d.firstCluster = chain[0];
        d.noFatChain = true;
        d.allocBytes = clusterBytes;
        d.data = new byte[(int) clusterBytes];
        d.dirty = true;
        dirs.put(name, d);
        appendEntry(root, entrySet(name, true, chain[0], clusterBytes, true));
        d.selfEntry = find("", name);
        return d;
    }

    /** Add a file into dirName ("" = root), replacing a same-name file. */
    public void addFile(String dirName, String name, long size, InputStream in,
                        Progress prog, long[] overall, long overallTotal) throws IOException {
        Dir d = dirName.isEmpty() ? root : ensureDir(dirName);
        Entry old = find(dirName, name);
        if (old != null) deleteEntry(old);
        long nClusters = Math.max(1, (size + clusterBytes - 1) / clusterBytes);
        long[] chain = allocClusters(nClusters);
        boolean contiguous = isContiguous(chain);
        // Write file data first.
        byte[] buf = new byte[256 * 1024];
        long done = 0;
        int ci = 0;
        long clusterOff = 0;
        while (done < size) {
            int want = (int) Math.min(buf.length, size - done);
            int filled = 0;
            while (filled < want) {
                int r = in.read(buf, filled, want - filled);
                if (r < 0) throw new IOException("unexpected EOF in " + name);
                filled += r;
            }
            int written = 0;
            while (written < filled) {
                int chunk = (int) Math.min(clusterBytes - clusterOff, filled - written);
                int padded = chunk;
                if (padded % 512 != 0) padded += 512 - (padded % 512);
                if (padded == chunk) {
                    io.write(clusterLba(chain[ci]) + clusterOff / 512, buf, written, chunk);
                } else {
                    byte[] pad = new byte[padded];
                    System.arraycopy(buf, written, pad, 0, chunk);
                    io.write(clusterLba(chain[ci]) + clusterOff / 512, pad, 0, padded);
                }
                written += chunk;
                clusterOff += chunk;
                if (clusterOff >= clusterBytes) { clusterOff = 0; ci++; }
            }
            done += filled;
            if (overall != null) {
                overall[0] += filled;
                if (prog != null) {
                    if (prog.isCancelled()) throw new IOException("cancelled");
                    prog.onProgress("multi|" + name, overall[0], overallTotal);
                }
            }
        }
        if (!contiguous) {
            byte[] f = fat();
            for (int i = 0; i < chain.length; i++)
                Fat32.p32(f, (int) (chain[i] * 4),
                        i == chain.length - 1 ? 0xFFFFFFFFL : chain[i + 1]);
            fatDirty = true;
        }
        appendEntry(d, entrySet(name, false, chain[0], size, contiguous));
    }

    public void addBytes(String dirName, String name, byte[] data) throws IOException {
        addFile(dirName, name, data.length, new java.io.ByteArrayInputStream(data),
                null, null, 0);
    }

    /** Delete a file (not a directory) by name; frees its clusters. */
    public boolean deleteFile(String dirName, String name) throws IOException {
        Entry e = find(dirName, name);
        if (e == null || e.dir) return false;
        deleteEntry(e);
        return true;
    }

    private void deleteEntry(Entry e) throws IOException {
        freeChain(e);
        for (int o = e.setOffset; o < e.setOffset + e.setBytes; o += 32)
            e.parent.data[o] &= 0x7F; // clear in-use bit
        e.parent.dirty = true;
        e.parent.entries.remove(e);
    }

    private void appendEntry(Dir d, byte[] set) throws IOException {
        int o = 0;
        while (o + 32 <= d.data.length && d.data[o] != 0) {
            int type = d.data[o] & 0xFF;
            if (type == 0x85) o += (1 + (d.data[o + 1] & 0xFF)) * 32;
            else o += 32;
        }
        // Reuse a deleted slot run if one fits exactly at a set boundary.
        int slot = findDeletedSlot(d, set.length);
        if (slot >= 0) o = slot;
        if (o + set.length > d.data.length) growDir(d, o + set.length);
        System.arraycopy(set, 0, d.data, o, set.length);
        d.dirty = true;
        // Refresh parsed entries (offsets may have shifted after grow: they don't).
        Dir keep = d;
        List<Entry> before = new ArrayList<Entry>(keep.entries);
        loadDirFromData(keep);
        if (before.size() > keep.entries.size()) throw new IOException("dir parse error");
    }

    private int findDeletedSlot(Dir d, int need) {
        int o = 0, runStart = -1, runLen = 0;
        while (o + 32 <= d.data.length) {
            int type = d.data[o] & 0xFF;
            if (type == 0) break;
            boolean deleted = (type & 0x80) == 0 && type != 0;
            if (deleted) {
                if (runStart < 0) { runStart = o; runLen = 32; }
                else runLen += 32;
                if (runLen >= need) return runStart;
            } else { runStart = -1; runLen = 0; }
            o += 32;
        }
        return -1;
    }

    private void loadDirFromData(Dir d) {
        d.entries.clear();
        int o = 0;
        while (o + 32 <= d.data.length) {
            int type = d.data[o] & 0xFF;
            if (type == 0) break;
            if (type == 0x85) {
                int setBytes = (1 + (d.data[o + 1] & 0xFF)) * 32;
                if (o + setBytes > d.data.length) break;
                Entry e = parseEntry(d, o, setBytes);
                if (e != null) d.entries.add(e);
                o += setBytes;
            } else o += 32;
        }
        // Keep selfEntry pointers of subdirs fresh.
        for (Dir sub : dirs.values())
            if (sub != root && sub.selfEntry != null && sub.selfEntry.parent == d)
                for (Entry e : d.entries)
                    if (e.name.equalsIgnoreCase(sub.name)) sub.selfEntry = e;
    }

    private void growDir(Dir d, int needBytes) throws IOException {
        long newClusters = (needBytes + clusterBytes - 1) / clusterBytes;
        long[] chain = allocClusters(newClusters);
        if (!isContiguous(chain)) {
            // Directory growth needs contiguity for NoFatChain; mark FAT chain.
            byte[] f = fat();
            for (int i = 0; i < chain.length; i++)
                Fat32.p32(f, (int) (chain[i] * 4),
                        i == chain.length - 1 ? 0xFFFFFFFFL : chain[i + 1]);
            fatDirty = true;
        }
        byte[] newData = new byte[(int) (newClusters * clusterBytes)];
        System.arraycopy(d.data, 0, newData, 0, d.data.length);
        // Free old clusters.
        Entry self = d.selfEntry;
        long[] oldChain = chainOf(d.firstCluster, d.noFatChain, d.allocBytes);
        for (long c : oldChain) setUsed(c, false);
        if (!d.noFatChain) {
            byte[] f = fat();
            for (long c : oldChain) Fat32.p32(f, (int) (c * 4), 0);
            fatDirty = true;
        }
        d.firstCluster = chain[0];
        d.noFatChain = isContiguous(chain);
        d.allocBytes = newData.length;
        d.data = newData;
        d.dirty = true;
        if (d == root) {
            rootFirst = chain[0];
        } else if (self != null) {
            // Patch parent entry: stream extension at setOffset+32.
            int so = self.setOffset + 32;
            self.parent.data[so + 1] = (byte) (d.noFatChain ? 0x03 : 0x01);
            Fat32.p64(self.parent.data, so + 8, d.allocBytes);
            Fat32.p32(self.parent.data, so + 20, d.firstCluster);
            Fat32.p64(self.parent.data, so + 24, d.allocBytes);
            fixEntryChecksum(self.parent.data, self.setOffset, self.setBytes);
            self.parent.dirty = true;
            self.firstCluster = d.firstCluster;
            self.size = d.allocBytes;
            self.noFatChain = d.noFatChain;
        }
    }

    /** Commit directories, bitmap, FAT, boot percent-used. Call last. */
    public void commit() throws IOException {
        for (Dir d : dirs.values()) {
            if (!d.dirty) continue;
            long[] chain = chainOf(d.firstCluster, d.noFatChain, d.allocBytes);
            writeClusters(chain, d.data);
            d.dirty = false;
        }
        // Bitmap (contiguous from bitmapFirst per exFAT spec).
        long bmClusters = (bitmapBytes + clusterBytes - 1) / clusterBytes;
        byte[] bm = new byte[(int) (bmClusters * clusterBytes)];
        System.arraycopy(bitmap, 0, bm, 0, bitmap.length);
        long[] bmChain = new long[(int) bmClusters];
        for (int i = 0; i < bmChain.length; i++) bmChain[i] = bitmapFirst + i;
        writeClusters(bmChain, bm);
        if (fatDirty && fat != null) {
            int chunk = 256 * 1024;
            for (int o = 0; o < fat.length; o += chunk) {
                int n = Math.min(chunk, fat.length - o);
                io.write(base + fatOffset + o / 512, fat, o, n);
            }
            fatDirty = false;
        }
        // Boot sectors: percent used + root cluster + checksum, main + backup.
        byte[] region = new byte[12 * 512];
        io.read(base, region, 0, region.length);
        long usedClusters = 0;
        for (long c = 2; c < clusters + 2; c++) if (used(c)) usedClusters++;
        region[112] = (byte) Math.min(100, usedClusters * 100 / Math.max(1, clusters));
        Fat32.p32(region, 96, rootFirst);
        int csum = bootChecksum(region);
        for (int i = 0; i < 512 / 4; i++) Fat32.p32(region, 11 * 512 + i * 4, csum);
        io.write(base, region, 0, region.length);
        io.write(base + 12, region, 0, region.length);
        io.sync();
    }

    private int bootChecksum(byte[] region) {
        int sum = 0;
        for (int i = 0; i < 11 * 512; i++) {
            if (i == 106 || i == 107 || i == 112) continue;
            sum = ((sum << 31) | (sum >>> 1)) + (region[i] & 0xFF);
        }
        return sum;
    }

    // ---------- entry construction (mirrors ExFatWriter) ----------
    private byte[] entrySet(String name, boolean dir, long firstCluster, long size,
                            boolean noFatChain) {
        int nameEntries = (name.length() + 14) / 15;
        int secondaries = 1 + nameEntries;
        byte[] set = new byte[(1 + secondaries) * 32];
        int ts = exfatTime();
        set[0] = (byte) 0x85;
        set[1] = (byte) secondaries;
        Fat32.p16(set, 4, dir ? 0x10 : 0x20);
        Fat32.p32(set, 8, ts); Fat32.p32(set, 12, ts); Fat32.p32(set, 16, ts);
        int o = 32;
        set[o] = (byte) 0xC0;
        set[o + 1] = (byte) (noFatChain ? 0x03 : 0x01);
        set[o + 3] = (byte) name.length();
        Fat32.p16(set, o + 4, nameHash(name));
        Fat32.p64(set, o + 8, size);
        Fat32.p32(set, o + 20, firstCluster);
        Fat32.p64(set, o + 24, size);
        for (int i = 0; i < nameEntries; i++) {
            int no = 64 + i * 32;
            set[no] = (byte) 0xC1;
            for (int j = 0; j < 15; j++) {
                int idx = i * 15 + j;
                if (idx < name.length()) Fat32.p16(set, no + 2 + j * 2, name.charAt(idx));
            }
        }
        fixEntryChecksum(set, 0, set.length);
        return set;
    }

    private void fixEntryChecksum(byte[] data, int off, int len) {
        int sum = 0;
        for (int i = 0; i < len; i++) {
            if (i == 2 || i == 3) continue;
            sum = ((sum << 15) | (sum >>> 1)) + (data[off + i] & 0xFF);
            sum &= 0xFFFF;
        }
        Fat32.p16(data, off + 2, sum);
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

    static int g16(byte[] b, int o) { return (b[o] & 0xFF) | ((b[o + 1] & 0xFF) << 8); }
    static long g32(byte[] b, int o) {
        return (b[o] & 0xFFL) | ((b[o + 1] & 0xFFL) << 8)
                | ((b[o + 2] & 0xFFL) << 16) | ((b[o + 3] & 0xFFL) << 24);
    }
    static long g64(byte[] b, int o) { return g32(b, o) | (g32(b, o + 4) << 32); }
}
