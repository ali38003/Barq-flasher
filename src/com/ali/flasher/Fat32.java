package com.ali.flasher;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.zip.CRC32;

/** FAT32 formatter + file writer, and partition-table (MBR/GPT) writer. Pure Java. */
public class Fat32 {
    public static final long PART_START = 2048; // 1 MiB aligned (in blocks)

    public static class Layout {
        public long partStart;      // blocks
        public long partSectors;    // sectors (=blocks here)
        public int bps;             // bytes per sector
        public int secPerClus;
        public int reserved;
        public long fatSize;        // sectors per FAT
        public long dataStart;      // sector offset within partition
        public long clusters;
        public String label;
    }

    // ---------- little-endian helpers ----------
    static void p16(byte[] b, int o, int v) { b[o] = (byte) v; b[o + 1] = (byte) (v >> 8); }
    static void p32(byte[] b, int o, long v) {
        b[o] = (byte) v; b[o + 1] = (byte) (v >> 8); b[o + 2] = (byte) (v >> 16); b[o + 3] = (byte) (v >> 24);
    }
    static void p64(byte[] b, int o, long v) { p32(b, o, v); p32(b, o + 4, v >> 32); }
    static void pStr(byte[] b, int o, String s, int len) {
        for (int i = 0; i < len; i++) b[o + i] = (byte) (i < s.length() ? s.charAt(i) : ' ');
    }


    /** Non-zero MBR disk signature (offset 440): Windows may refuse a
     *  drive letter for a restored drive whose signature is zero. */
    static void putDiskSignature(byte[] mbr) {
        if (mbr.length < 444) return;
        if ((mbr[440] | mbr[441] | mbr[442] | mbr[443]) != 0) return;
        long v = UUID.randomUUID().getMostSignificantBits()
                ^ System.nanoTime();
        if ((int) v == 0) v = 0x414C4946L; // "ALIF"
        p32(mbr, 440, v);
    }

    /** Write MBR or GPT with one partition starting at PART_START. Returns partition sectors. */
    public static long writePartitionTable(BlockIO io, boolean gpt, int mbrType, String name)
            throws IOException {
        int bps = io.blockSize();
        long total = io.totalBlocks();
        long partStart = PART_START;
        long partEnd = gpt ? total - 34 : total - 1; // inclusive
        long partSectors = partEnd - partStart + 1;
        if (partSectors < 65536) throw new IOException("drive too small");
        byte[] zero = new byte[bps];

        if (!gpt) {
            byte[] mbr = new byte[bps];
            int e = 446;
            mbr[e] = (byte) 0x80; // active/bootable
            mbr[e + 1] = 0x00; mbr[e + 2] = 0x02; mbr[e + 3] = 0x00; // start CHS dummy
            mbr[e + 4] = (byte) mbrType;
            mbr[e + 5] = (byte) 0xFE; mbr[e + 6] = (byte) 0xFF; mbr[e + 7] = (byte) 0xFF;
            p32(mbr, e + 8, partStart);
            p32(mbr, e + 12, Math.min(partSectors, 0xFFFFFFFFL));
            putDiskSignature(mbr);
            mbr[510] = 0x55; mbr[511] = (byte) 0xAA;
            io.write(0, mbr, 0, bps);
            // wipe old GPT header location
            io.write(1, zero, 0, bps);
            io.write(total - 1, zero, 0, bps);
        } else {
            // Protective MBR
            byte[] mbr = new byte[bps];
            int e = 446;
            mbr[e + 4] = (byte) 0xEE;
            mbr[e + 1] = 0x00; mbr[e + 2] = 0x02; mbr[e + 3] = 0x00;
            mbr[e + 5] = (byte) 0xFE; mbr[e + 6] = (byte) 0xFF; mbr[e + 7] = (byte) 0xFF;
            p32(mbr, e + 8, 1);
            p32(mbr, e + 12, Math.min(total - 1, 0xFFFFFFFFL));
            putDiskSignature(mbr);
            mbr[510] = 0x55; mbr[511] = (byte) 0xAA;
            io.write(0, mbr, 0, bps);

            int entrySectors = (128 * 128 + bps - 1) / bps;
            byte[] entries = new byte[entrySectors * bps];
            // Microsoft Basic Data GUID EBD0A0A2-B9E5-4433-87C0-68B6B72699C7 (LE fields)
            byte[] typeGuid = guid("EBD0A0A2-B9E5-4433-87C0-68B6B72699C7");
            System.arraycopy(typeGuid, 0, entries, 0, 16);
            System.arraycopy(guid(UUID.randomUUID().toString()), 0, entries, 16, 16);
            p64(entries, 32, partStart);
            p64(entries, 40, partEnd);
            p64(entries, 48, 0); // attributes
            String nm = name == null ? "ALI" : name;
            for (int i = 0; i < Math.min(nm.length(), 36); i++)
                p16(entries, 56 + i * 2, nm.charAt(i));
            CRC32 crc = new CRC32();
            crc.update(entries, 0, 128 * 128);
            long entriesCrc = crc.getValue();

            byte[] diskGuid = guid(UUID.randomUUID().toString());
            byte[] header = gptHeader(bps, 1, total - 1, 2, total, partStart, partEnd,
                    entrySectors, entriesCrc, diskGuid);
            io.write(1, header, 0, bps);
            io.write(2, entries, 0, entries.length);
            long backupEntriesLba = total - 1 - entrySectors;
            byte[] backupHeader = gptHeader(bps, total - 1, 1, backupEntriesLba, total,
                    partStart, partEnd, entrySectors, entriesCrc, diskGuid);
            io.write(backupEntriesLba, entries, 0, entries.length);
            io.write(total - 1, backupHeader, 0, bps);
        }
        return partSectors;
    }

    private static byte[] gptHeader(int bps, long myLba, long altLba, long entriesLba,
                                    long total, long partStart, long partEnd,
                                    int entrySectors, long entriesCrc, byte[] diskGuid) {
        byte[] h = new byte[bps];
        pStr(h, 0, "EFI PART", 8);
        p32(h, 8, 0x00010000);      // revision 1.0
        p32(h, 12, 92);             // header size
        p64(h, 24, myLba);
        p64(h, 32, altLba);
        p64(h, 40, 2 + entrySectors);           // first usable
        p64(h, 48, total - 2 - entrySectors);   // last usable
        System.arraycopy(diskGuid, 0, h, 56, 16);
        p64(h, 72, entriesLba);
        p32(h, 80, 128);            // number of entries
        p32(h, 84, 128);            // entry size
        p32(h, 88, entriesCrc);
        CRC32 crc = new CRC32();
        crc.update(h, 0, 92);
        p32(h, 16, crc.getValue());
        return h;
    }

    static byte[] guid(String s) {
        String[] p = s.split("-");
        byte[] g = new byte[16];
        long d1 = Long.parseLong(p[0], 16), d2 = Long.parseLong(p[1], 16), d3 = Long.parseLong(p[2], 16);
        p32(g, 0, d1); p16(g, 4, (int) d2); p16(g, 6, (int) d3);
        String rest = p[3] + p[4];
        for (int i = 0; i < 8; i++)
            g[8 + i] = (byte) Integer.parseInt(rest.substring(i * 2, i * 2 + 2), 16);
        return g;
    }

    /**
     * MBR/GPT with two partitions: p1 (boot/files) + p2 (persistence).
     * Returns {p1Start, p1Sectors, p2Start, p2Sectors} in blocks.
     */
    public static long[] writeTwoPartitionTable(BlockIO io, boolean gpt,
            int mbrType1, String name1, String name2, long p2Sectors)
            throws IOException {
        return writeTwoPartitionTable(io, gpt, mbrType1, name1, name2, p2Sectors, false);
    }

    static long[] writeTwoPartitionTable(BlockIO io, boolean gpt, int mbrType1,
            String name1, String name2, long p2Sectors, boolean ntfs) throws IOException {
        int bps = io.blockSize();
        long total = io.totalBlocks();
        long p1Start = PART_START;
        long usableEnd = gpt ? total - 34 : total - 1; // inclusive
        long p2Start = usableEnd - p2Sectors + 1;
        p2Start -= p2Start % 8;
        long p1Sectors = p2Start - p1Start;
        if (p1Sectors < 65536 || p2Sectors <= 0)
            throw new IOException("drive too small for persistence partition");
        byte[] zero = new byte[bps];
        if (!gpt) {
            byte[] mbr = new byte[bps];
            int e = 446;
            mbr[e] = (byte) 0x80;
            mbr[e + 1] = 0x00; mbr[e + 2] = 0x02; mbr[e + 3] = 0x00;
            mbr[e + 4] = (byte) mbrType1;
            mbr[e + 5] = (byte) 0xFE; mbr[e + 6] = (byte) 0xFF; mbr[e + 7] = (byte) 0xFF;
            p32(mbr, e + 8, p1Start);
            p32(mbr, e + 12, Math.min(p1Sectors, 0xFFFFFFFFL));
            e = 462;
            mbr[e + 1] = 0x00; mbr[e + 2] = 0x02; mbr[e + 3] = 0x00;
            mbr[e + 4] = (byte) (ntfs ? 7 : 0x83);
            mbr[e + 5] = (byte) 0xFE; mbr[e + 6] = (byte) 0xFF; mbr[e + 7] = (byte) 0xFF;
            p32(mbr, e + 8, p2Start);
            p32(mbr, e + 12, Math.min(p2Sectors, 0xFFFFFFFFL));
            putDiskSignature(mbr);
            mbr[510] = 0x55; mbr[511] = (byte) 0xAA;
            io.write(0, mbr, 0, bps);
            io.write(1, zero, 0, bps);
            io.write(total - 1, zero, 0, bps);
        } else {
            byte[] mbr = new byte[bps];
            mbr[446 + 4] = (byte) 0xEE;
            mbr[446 + 1] = 0x00; mbr[446 + 2] = 0x02; mbr[446 + 3] = 0x00;
            mbr[446 + 5] = (byte) 0xFE; mbr[446 + 6] = (byte) 0xFF; mbr[446 + 7] = (byte) 0xFF;
            p32(mbr, 446 + 8, 1);
            p32(mbr, 446 + 12, Math.min(total - 1, 0xFFFFFFFFL));
            putDiskSignature(mbr);
            mbr[510] = 0x55; mbr[511] = (byte) 0xAA;
            io.write(0, mbr, 0, bps);
            int entrySectors = (128 * 128 + bps - 1) / bps;
            byte[] entries = new byte[entrySectors * bps];
            // p1 Microsoft Basic Data
            System.arraycopy(guid("EBD0A0A2-B9E5-4433-87C0-68B6B72699C7"),
                    0, entries, 0, 16);
            System.arraycopy(guid(UUID.randomUUID().toString()), 0, entries, 16, 16);
            p64(entries, 32, p1Start);
            p64(entries, 40, p1Start + p1Sectors - 1);
            String n1 = name1 == null ? "ALI" : name1;
            for (int i = 0; i < Math.min(n1.length(), 36); i++)
                p16(entries, 56 + i * 2, n1.charAt(i));
            // p2 NTFS data or Linux persistence
            System.arraycopy(guid(ntfs ? "EBD0A0A2-B9E5-4433-87C0-68B6B72699C7" : "0FC63DAF-8483-4772-8E79-3D69D8477DE4"),
                    0, entries, 128, 16);
            System.arraycopy(guid(UUID.randomUUID().toString()), 0, entries, 144, 16);
            p64(entries, 160, p2Start);
            p64(entries, 168, p2Start + p2Sectors - 1);
            String n2 = name2 == null ? "persistence" : name2;
            for (int i = 0; i < Math.min(n2.length(), 36); i++)
                p16(entries, 184 + i * 2, n2.charAt(i));
            byte[] diskGuid = guid(UUID.randomUUID().toString());
            byte[] header = gptHeader(bps, 1, total - 1, 2, total, p1Start,
                    usableEnd, entrySectors, entriesCrc(entries), diskGuid);
            io.write(1, header, 0, bps);
            io.write(2, entries, 0, entries.length);
            long backupEntriesLba = total - 1 - entrySectors;
            byte[] backup = gptHeader(bps, total - 1, 1, backupEntriesLba, total,
                    p1Start, usableEnd, entrySectors, entriesCrc(entries), diskGuid);
            io.write(backupEntriesLba, entries, 0, entries.length);
            io.write(total - 1, backup, 0, bps);
        }
        return new long[]{p1Start, p1Sectors, p2Start, p2Sectors};
    }

    private static long entriesCrc(byte[] entries) {
        CRC32 crc = new CRC32();
        crc.update(entries, 0, 128 * 128);
        return crc.getValue();
    }

    // ---------- FAT32 format ----------
    public static Layout format(BlockIO io, boolean gpt, String label, Progress prog)
            throws IOException {
        return format(io, gpt, label, 0, prog);
    }

    /** clusterKb 0 = auto (size-based default); otherwise 4/8/16/32/64. */
    public static Layout format(BlockIO io, boolean gpt, String label, int clusterKb,
                                Progress prog) throws IOException {
        int bps = io.blockSize();
        if (bps != 512 && bps != 4096) throw new IOException("unsupported block size " + bps);
        long partSectors = writePartitionTable(io, gpt, 0x0C, label);
        return formatAt(io, PART_START, partSectors, label, clusterKb, prog);
    }

    /** Format FAT32 inside an existing partition range (no table written). */
    public static Layout formatAt(BlockIO io, long partStart, long partSectors,
                                  String label, Progress prog) throws IOException {
        return formatAt(io, partStart, partSectors, label, 0, prog);
    }

    public static Layout formatAt(BlockIO io, long partStart, long partSectors,
                                  String label, int clusterKb, Progress prog)
            throws IOException {
        int bps = io.blockSize();
        if (bps != 512 && bps != 4096) throw new IOException("unsupported block size " + bps);
        Layout l = new Layout();
        l.partStart = partStart;
        l.partSectors = partSectors;
        l.bps = bps;
        l.label = label == null ? "ALI FLASH" : label;
        long sizeGB = partSectors * (long) bps / (1024L * 1024 * 1024);
        int spc512 = sizeGB <= 2 ? 4 : sizeGB <= 8 ? 8 : sizeGB <= 16 ? 16 : sizeGB <= 32 ? 32 : 64;
        l.secPerClus = Math.max(1, spc512 * 512 / bps);
        if (clusterKb > 0) {
            int want = Math.max(1, clusterKb * 1024 / bps);
            // FAT32 needs >= 65525 clusters; shrink the cluster until valid.
            while (want > 1 && partSectors / want < 65525) want /= 2;
            l.secPerClus = want;
        }
        l.reserved = 32 * 512 / bps;
        if (l.reserved < 8) l.reserved = 8;
        long fatSize = 1;
        for (int i = 0; i < 16; i++) {
            long dataSec = partSectors - l.reserved - 2 * fatSize;
            long clusters = dataSec / l.secPerClus;
            long need = ((clusters + 2) * 4 + bps - 1) / bps;
            if (need == fatSize) break;
            fatSize = need;
        }
        l.fatSize = fatSize;
        l.dataStart = l.reserved + 2 * fatSize;
        l.clusters = (partSectors - l.dataStart) / l.secPerClus;

        byte[] boot = new byte[bps];
        boot[0] = (byte) 0xEB; boot[1] = 0x58; boot[2] = (byte) 0x90;
        pStr(boot, 3, "ALI     ", 8);
        p16(boot, 11, bps);
        boot[13] = (byte) l.secPerClus;
        p16(boot, 14, l.reserved);
        boot[16] = 2;                       // FATs
        p16(boot, 17, 0);                   // root entries (FAT32: 0)
        p16(boot, 19, 0);                   // total16
        boot[21] = (byte) 0xF8;             // media
        p16(boot, 22, 0);                   // fat size 16
        p16(boot, 24, 63);                  // sectors/track
        p16(boot, 26, 255);                 // heads
        p32(boot, 28, partStart);           // hidden
        p32(boot, 32, Math.min(partSectors, 0xFFFFFFFFL));
        p32(boot, 36, fatSize);
        p16(boot, 40, 0);                   // ext flags
        p16(boot, 42, 0);                   // fs version
        p32(boot, 44, 2);                   // root cluster
        p16(boot, 48, 1);                   // FSInfo sector
        p16(boot, 50, 6);                   // backup boot sector
        boot[64] = (byte) 0x80;             // drive number
        boot[66] = 0x29;                    // boot signature
        p32(boot, 67, (int) (System.currentTimeMillis() & 0xFFFFFFFFL));
        pStr(boot, 71, l.label.toUpperCase(), 11);
        pStr(boot, 82, "FAT32   ", 8);
        boot[510] = 0x55; boot[511] = (byte) 0xAA;

        byte[] fsinfo = new byte[bps];
        p32(fsinfo, 0, 0x41615252);
        p32(fsinfo, 484, 0x61417272);
        p32(fsinfo, 488, l.clusters - 1);   // free clusters
        p32(fsinfo, 492, 3);                // next free
        p32(fsinfo, 508, 0xAA550000);

        long base = l.partStart;
        io.write(base, boot, 0, bps);
        io.write(base + 1, fsinfo, 0, bps);
        byte[] zero = new byte[bps];
        io.write(base + 2, zero, 0, bps);
        io.write(base + 6, boot, 0, bps);
        io.write(base + 7, fsinfo, 0, bps);
        io.write(base + 8, zero, 0, bps);

        // Zero both FATs, then set reserved entries + root EOC.
        long fatBytes = fatSize * bps;
        if (prog != null) prog.onProgress("format", 0, fatBytes * 2);
        byte[] chunk = new byte[256 * 1024];
        long written = 0;
        for (int f = 0; f < 2; f++) {
            long fatLba = base + l.reserved + f * fatSize;
            long remaining = fatSize;
            long lba = fatLba;
            while (remaining > 0) {
                int secs = (int) Math.min(remaining, chunk.length / bps);
                io.write(lba, chunk, 0, secs * bps);
                lba += secs; remaining -= secs;
                written += (long) secs * bps;
                if (prog != null) {
                    if (prog.isCancelled()) throw new IOException("cancelled");
                    prog.onProgress("format", written, fatBytes * 2);
                }
            }
            byte[] first = new byte[bps];
            p32(first, 0, 0x0FFFFFF8L);
            p32(first, 4, 0x0FFFFFFFL);
            p32(first, 8, 0x0FFFFFFFL); // root cluster EOC
            io.write(fatLba, first, 0, bps);
        }
        // Zero root directory cluster
        byte[] rootZero = new byte[l.secPerClus * bps];
        io.write(base + l.dataStart, rootZero, 0, rootZero.length);
        io.sync();
        return l;
    }

    // ---------- FAT32 file writer (for Windows UEFI mode) ----------
    public static class Writer {
        private final BlockIO io;
        private final Layout l;
        private final byte[] fat;
        private long nextCluster = 3;
        private final Node root = new Node("", true);
        private final Map<String, Node> dirs = new HashMap<String, Node>();

        static class Node {
            String name; boolean dir; long size; long firstCluster = 0;
            List<Node> children = new ArrayList<Node>();
            Node(String n, boolean d) { name = n; dir = d; }
        }

        public Writer(BlockIO io, Layout l) throws IOException {
            this.io = io; this.l = l;
            long fatBytes = l.fatSize * l.bps;
            if (fatBytes > 64L * 1024 * 1024) throw new IOException("drive too large for file mode");
            fat = new byte[(int) fatBytes];
            setFat(0, 0x0FFFFFF8L); setFat(1, 0x0FFFFFFFL); setFat(2, 0x0FFFFFFFL);
            root.firstCluster = 2;
            dirs.put("", root);
        }

        private void setFat(long clus, long val) { p32(fat, (int) (clus * 4), val); }
        private long clusterLba(long clus) {
            return l.partStart + l.dataStart + (clus - 2) * l.secPerClus;
        }
        private int clusterBytes() { return l.secPerClus * l.bps; }

        private long allocChain(long bytes) throws IOException {
            long count = Math.max(1, (bytes + clusterBytes() - 1) / clusterBytes());
            if (nextCluster + count - 2 > l.clusters) throw new IOException("not enough space on drive");
            long first = nextCluster;
            for (long i = 0; i < count; i++) {
                setFat(nextCluster, i == count - 1 ? 0x0FFFFFFFL : nextCluster + 1);
                nextCluster++;
            }
            return first;
        }

        public Node ensureDir(String path) throws IOException {
            path = normalize(path);
            if (path.isEmpty()) return root;
            Node existing = dirs.get(path.toLowerCase());
            if (existing != null) return existing;
            int slash = path.lastIndexOf('/');
            String parentPath = slash < 0 ? "" : path.substring(0, slash);
            String name = slash < 0 ? path : path.substring(slash + 1);
            Node parent = ensureDir(parentPath);
            Node n = new Node(name, true);
            n.firstCluster = allocChain(clusterBytes());
            parent.children.add(n);
            dirs.put(path.toLowerCase(), n);
            return n;
        }

        /** Stream a file into the filesystem. Path like "EFI/BOOT/BOOTX64.EFI". */
        public void addFile(String path, long size, InputStream in, Progress prog,
                            long[] globalDone, long globalTotal) throws IOException {
            path = normalize(path);
            int slash = path.lastIndexOf('/');
            String parentPath = slash < 0 ? "" : path.substring(0, slash);
            String name = slash < 0 ? path : path.substring(slash + 1);
            Node parent = ensureDir(parentPath);
            Node n = new Node(name, false);
            n.size = size;
            parent.children.add(n);
            if (size == 0) { n.firstCluster = 0; return; }
            n.firstCluster = allocChain(size);
            byte[] buf = new byte[clusterBytes()];
            long remaining = size;
            long clus = n.firstCluster;
            while (remaining > 0) {
                int want = (int) Math.min(clusterBytes(), remaining);
                int got = 0;
                while (got < want) {
                    int r = in.read(buf, got, want - got);
                    if (r < 0) throw new IOException("unexpected EOF in " + path);
                    got += r;
                }
                for (int i = want; i < buf.length; i++) buf[i] = 0;
                io.write(clusterLba(clus), buf, 0, buf.length);
                remaining -= want;
                clus++;
                if (prog != null) {
                    if (prog.isCancelled()) throw new IOException("cancelled");
                    globalDone[0] += want;
                    prog.onProgress("write", globalDone[0], globalTotal);
                }
            }
        }

        /** Write directory entries + both FATs + FSInfo. Call once at the end. */
        public void finish() throws IOException {
            writeDir(root, null);
            for (int f = 0; f < 2; f++) {
                long fatLba = l.partStart + l.reserved + f * l.fatSize;
                int secsPerChunk = Math.max(1, (256 * 1024) / l.bps);
                for (long s = 0; s < l.fatSize; s += secsPerChunk) {
                    int secs = (int) Math.min(secsPerChunk, l.fatSize - s);
                    io.write(fatLba + s, fat, (int) (s * l.bps), secs * l.bps);
                }
            }
            // Update FSInfo free count
            byte[] fsinfo = new byte[l.bps];
            io.read(l.partStart + 1, fsinfo, 0, l.bps);
            long used = nextCluster - 2;
            p32(fsinfo, 488, Math.max(0, l.clusters - used));
            p32(fsinfo, 492, nextCluster);
            io.write(l.partStart + 1, fsinfo, 0, l.bps);
            io.write(l.partStart + 7, fsinfo, 0, l.bps);
            io.sync();
        }

        private void writeDir(Node dir, Node parent) throws IOException {
            List<byte[]> entries = new ArrayList<byte[]>();
            if (parent == null) {
                byte[] vol = new byte[32];
                pStr(vol, 0, l.label.toUpperCase(), 11);
                vol[11] = 0x08; // volume label
                stamp(vol);
                entries.add(vol);
            } else {
                entries.add(dotEntry(".", dir.firstCluster));
                entries.add(dotEntry("..", parent == root ? 0 : parent.firstCluster));
            }
            Map<String, Integer> usedSfn = new HashMap<String, Integer>();
            for (Node child : dir.children) {
                String sfn = makeSfn(child.name, usedSfn);
                entries.addAll(lfnEntries(child.name, sfn));
                byte[] e = new byte[32];
                pStr(e, 0, sfn, 11);
                e[11] = (byte) (child.dir ? 0x10 : 0x20);
                stamp(e);
                p16(e, 20, (int) (child.firstCluster >> 16));
                p16(e, 26, (int) (child.firstCluster & 0xFFFF));
                p32(e, 28, child.dir ? 0 : child.size);
                entries.add(e);
            }
            int totalBytes = entries.size() * 32;
            int needClusters = Math.max(1, (totalBytes + clusterBytes() - 1) / clusterBytes());
            // Extend chain if the directory outgrew its first cluster.
            long last = dir.firstCluster;
            // count current chain length by walking FAT
            int chainLen = 1;
            long c = dir.firstCluster;
            while (true) {
                long v = getFat(c);
                if (v >= 0x0FFFFFF8L) break;
                c = v; chainLen++;
            }
            last = c;
            while (chainLen < needClusters) {
                long nc = allocChain(clusterBytes());
                setFat(last, nc);
                last = nc; chainLen++;
            }
            byte[] buf = new byte[chainLen * clusterBytes()];
            int off = 0;
            for (byte[] e : entries) { System.arraycopy(e, 0, buf, off, 32); off += 32; }
            // write cluster by cluster following chain
            long clus = dir.firstCluster;
            int pos = 0;
            while (pos < buf.length) {
                io.write(clusterLba(clus), buf, pos, clusterBytes());
                pos += clusterBytes();
                long v = getFat(clus);
                if (v >= 0x0FFFFFF8L) break;
                clus = v;
            }
            for (Node child : dir.children)
                if (child.dir) writeDir(child, dir);
        }

        private long getFat(long clus) {
            int o = (int) (clus * 4);
            return (fat[o] & 0xFFL) | ((fat[o + 1] & 0xFFL) << 8)
                    | ((fat[o + 2] & 0xFFL) << 16) | ((fat[o + 3] & 0xFFL) << 24);
        }

        private byte[] dotEntry(String name, long clus) {
            byte[] e = new byte[32];
            pStr(e, 0, name, 11);
            e[11] = 0x10;
            stamp(e);
            p16(e, 20, (int) (clus >> 16));
            p16(e, 26, (int) (clus & 0xFFFF));
            return e;
        }

        private void stamp(byte[] e) {
            Calendar cal = Calendar.getInstance();
            int time = (cal.get(Calendar.HOUR_OF_DAY) << 11)
                    | (cal.get(Calendar.MINUTE) << 5) | (cal.get(Calendar.SECOND) / 2);
            int date = ((cal.get(Calendar.YEAR) - 1980) << 9)
                    | ((cal.get(Calendar.MONTH) + 1) << 5) | cal.get(Calendar.DAY_OF_MONTH);
            p16(e, 14, time); p16(e, 16, date); // creation
            p16(e, 18, date);                   // access
            p16(e, 22, time); p16(e, 24, date); // write
        }

        private String makeSfn(String name, Map<String, Integer> used) {
            String base = name, ext = "";
            int dot = name.lastIndexOf('.');
            if (dot > 0) { base = name.substring(0, dot); ext = name.substring(dot + 1); }
            base = cleanSfn(base); ext = cleanSfn(ext);
            if (base.isEmpty()) base = "FILE";
            String cand;
            int n = 0;
            while (true) {
                String b = base;
                if (n > 0) {
                    String suffix = "~" + n;
                    b = base.substring(0, Math.min(base.length(), 8 - suffix.length())) + suffix;
                } else if (b.length() > 8) {
                    b = b.substring(0, 6) + "~1";
                    n = 1;
                }
                cand = pad(b, 8) + pad(ext.length() > 3 ? ext.substring(0, 3) : ext, 3);
                if (!used.containsKey(cand)) { used.put(cand, 1); return cand; }
                n++;
            }
        }

        private String cleanSfn(String s) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < s.length(); i++) {
                char c = Character.toUpperCase(s.charAt(i));
                if ((c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                        || "$%'-_@~`!(){}^#&".indexOf(c) >= 0) sb.append(c);
            }
            return sb.toString();
        }

        private String pad(String s, int len) {
            StringBuilder sb = new StringBuilder(s);
            while (sb.length() < len) sb.append(' ');
            return sb.toString();
        }

        private List<byte[]> lfnEntries(String name, String sfn) {
            List<byte[]> out = new ArrayList<byte[]>();
            // Skip LFN if name already fits 8.3 uppercase exactly.
            String trimmed = (sfn.substring(0, 8).trim()
                    + (sfn.substring(8).trim().isEmpty() ? "" : "." + sfn.substring(8).trim()));
            if (trimmed.equals(name)) return out;
            int checksum = 0;
            for (int i = 0; i < 11; i++)
                checksum = (((checksum & 1) << 7) + (checksum >> 1) + (sfn.charAt(i) & 0xFF)) & 0xFF;
            int parts = (name.length() + 12) / 13;
            for (int p = parts; p >= 1; p--) {
                byte[] e = new byte[32];
                e[0] = (byte) (p | (p == parts ? 0x40 : 0));
                e[11] = 0x0F; // LFN attribute
                e[12] = 0;
                e[13] = (byte) checksum;
                int[] slots = {1, 3, 5, 7, 9, 14, 16, 18, 20, 22, 24, 28, 30};
                for (int i = 0; i < 13; i++) {
                    int idx = (p - 1) * 13 + i;
                    int ch;
                    if (idx < name.length()) ch = name.charAt(idx);
                    else if (idx == name.length()) ch = 0x0000;
                    else ch = 0xFFFF;
                    p16(e, slots[i], ch);
                }
                out.add(e);
            }
            return out;
        }

        static String normalize(String path) {
            String p = path.replace('\\', '/');
            while (p.startsWith("/")) p = p.substring(1);
            while (p.endsWith("/")) p = p.substring(0, p.length() - 1);
            return p;
        }
    }
}
