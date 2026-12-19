package com.ali.flasher;

import java.io.IOException;

/** Minimal exFAT formatter (format/restore only; file mode uses FAT32). Pure Java. */
public class ExFat {
    public static void format(BlockIO io, boolean gpt, String label, Progress prog)
            throws IOException {
        format(io, gpt, label, 0, prog);
    }

    /** clusterKb 0 = auto; otherwise 4/8/16/32/64. */
    public static void format(BlockIO io, boolean gpt, String label, int clusterKb,
                              Progress prog) throws IOException {
        int bps = io.blockSize();
        if (bps != 512 && bps != 4096) throw new IOException("unsupported block size " + bps);
        long partSectors = Fat32.writePartitionTable(io, gpt, 0x07, label);
        long base = Fat32.PART_START;
        long sizeGB = partSectors * (long) bps / (1024L * 1024 * 1024);
        int spc = clusterKb > 0 ? Math.max(1, clusterKb * 1024 / bps)
                : sizeGB <= 4 ? Math.max(1, 8 * 512 / bps) : Math.max(1, 64 * 512 / bps);
        int bpsShift = bps == 512 ? 9 : 12;
        int spcShift = Integer.numberOfTrailingZeros(spc);

        long fatOffset = 128 * 512 / bps;
        long fatLength = 1, heapOffset = 0, clusters = 0;
        for (int i = 0; i < 16; i++) {
            heapOffset = fatOffset + fatLength;
            long rem = heapOffset % spc;
            if (rem != 0) heapOffset += spc - rem;
            clusters = (partSectors - heapOffset) / spc;
            long need = ((clusters + 2) * 4 + bps - 1) / bps;
            if (need == fatLength) break;
            fatLength = need;
        }
        long clusterBytes = (long) spc * bps;
        long bitmapBytes = (clusters + 7) / 8;
        long bitmapClusters = Math.max(1, (bitmapBytes + clusterBytes - 1) / clusterBytes);
        byte[] upcase = buildUpcase();
        long upcaseClusters = (upcase.length + clusterBytes - 1) / clusterBytes;
        long bitmapFirst = 2;
        long upcaseFirst = bitmapFirst + bitmapClusters;
        long rootFirst = upcaseFirst + upcaseClusters;
        long usedClusters = bitmapClusters + upcaseClusters + 1;

        // ---- FAT ----
        byte[] fat = new byte[(int) Math.min(fatLength * bps, 64L * 1024 * 1024)];
        if (fatLength * bps > fat.length) throw new IOException("drive too large");
        Fat32.p32(fat, 0, 0xFFFFFFF8L);
        Fat32.p32(fat, 4, 0xFFFFFFFFL);
        chain(fat, bitmapFirst, bitmapClusters);
        chain(fat, upcaseFirst, upcaseClusters);
        chain(fat, rootFirst, 1);
        writeSectors(io, base + fatOffset, fat, bps, prog, "format");

        // ---- bitmap ----
        byte[] bitmap = new byte[(int) (bitmapClusters * clusterBytes)];
        for (long i = 0; i < usedClusters; i++)
            bitmap[(int) (i / 8)] |= (byte) (1 << (i % 8));
        writeSectors(io, clusterLba(base, heapOffset, spc, bitmapFirst), bitmap, bps, null, null);

        // ---- upcase table ----
        byte[] upPadded = new byte[(int) (upcaseClusters * clusterBytes)];
        System.arraycopy(upcase, 0, upPadded, 0, upcase.length);
        writeSectors(io, clusterLba(base, heapOffset, spc, upcaseFirst), upPadded, bps, null, null);

        // ---- root directory ----
        byte[] root = new byte[(int) clusterBytes];
        String lbl = label == null ? "ALI FLASH" : label;
        if (lbl.length() > 11) lbl = lbl.substring(0, 11);
        root[0] = (byte) 0x83;
        root[1] = (byte) lbl.length();
        for (int i = 0; i < lbl.length(); i++) Fat32.p16(root, 2 + i * 2, lbl.charAt(i));
        root[32] = (byte) 0x81; // allocation bitmap
        root[33] = 0;
        Fat32.p32(root, 32 + 20, bitmapFirst);
        Fat32.p64(root, 32 + 24, bitmapBytes);
        root[64] = (byte) 0x82; // upcase table
        Fat32.p32(root, 64 + 4, checksum(upcase, upcase.length));
        Fat32.p32(root, 64 + 20, upcaseFirst);
        Fat32.p64(root, 64 + 24, upcase.length);
        writeSectors(io, clusterLba(base, heapOffset, spc, rootFirst), root, bps, null, null);

        // ---- boot region (main + backup) ----
        byte[] bootRegion = new byte[12 * bps];
        byte[] boot = bootRegion;
        boot[0] = (byte) 0xEB; boot[1] = 0x76; boot[2] = (byte) 0x90;
        Fat32.pStr(boot, 3, "EXFAT   ", 8);
        // bytes 53..63 must be zero
        Fat32.p64(boot, 64, base);                 // partition offset
        Fat32.p64(boot, 72, partSectors);          // volume length
        Fat32.p32(boot, 80, fatOffset);
        Fat32.p32(boot, 84, fatLength);
        Fat32.p32(boot, 88, heapOffset);
        Fat32.p32(boot, 92, clusters);
        Fat32.p32(boot, 96, rootFirst);
        Fat32.p32(boot, 100, (int) (System.currentTimeMillis() & 0xFFFFFFFFL));
        Fat32.p16(boot, 104, 0x0100);              // fs revision
        Fat32.p16(boot, 106, 0);                   // volume flags
        boot[108] = (byte) bpsShift;
        boot[109] = (byte) spcShift;
        boot[110] = 1;                             // number of FATs
        boot[111] = (byte) 0x80;                   // drive select
        boot[112] = (byte) Math.min(100, usedClusters * 100 / Math.max(1, clusters));
        boot[510] = 0x55; boot[511] = (byte) 0xAA;
        for (int s = 1; s <= 8; s++) {
            int o = s * bps;
            bootRegion[o + 510] = 0x55; bootRegion[o + 511] = (byte) 0xAA;
        }
        int csum = bootChecksum(bootRegion, bps);
        for (int i = 0; i < bps / 4; i++)
            Fat32.p32(bootRegion, 11 * bps + i * 4, csum);
        writeSectors(io, base, bootRegion, bps, null, null);
        writeSectors(io, base + 12, bootRegion, bps, null, null);
        io.sync();
    }

    private static long clusterLba(long base, long heapOffset, int spc, long clus) {
        return base + heapOffset + (clus - 2) * spc;
    }

    private static void chain(byte[] fat, long first, long count) {
        for (long i = 0; i < count; i++)
            Fat32.p32(fat, (int) ((first + i) * 4), i == count - 1 ? 0xFFFFFFFFL : first + i + 1);
    }

    private static void writeSectors(BlockIO io, long lba, byte[] data, int bps,
                                     Progress prog, String phase) throws IOException {
        int chunkSecs = Math.max(1, (256 * 1024) / bps);
        long totalSecs = data.length / bps;
        for (long s = 0; s < totalSecs; s += chunkSecs) {
            int secs = (int) Math.min(chunkSecs, totalSecs - s);
            io.write(lba + s, data, (int) (s * bps), secs * bps);
            if (prog != null && phase != null) {
                if (prog.isCancelled()) throw new IOException("cancelled");
                prog.onProgress(phase, (s + secs) * bps, data.length);
            }
        }
    }

    static int checksum(byte[] data, int len) {
        int sum = 0;
        for (int i = 0; i < len; i++)
            sum = ((sum << 31) | (sum >>> 1)) + (data[i] & 0xFF);
        return sum;
    }

    private static int bootChecksum(byte[] region, int bps) {
        int sum = 0;
        int len = 11 * bps;
        for (int i = 0; i < len; i++) {
            if (i == 106 || i == 107 || i == 112) continue;
            sum = ((sum << 31) | (sum >>> 1)) + (region[i] & 0xFF);
        }
        return sum;
    }

    private static byte[] buildUpcase() {
        byte[] t = new byte[65536 * 2];
        for (int i = 0; i < 65536; i++) {
            int up = i;
            if (i >= 'a' && i <= 'z') up = i - 32;
            else if (i >= 0xE0 && i <= 0xFE && i != 0xF7) up = i - 32;
            Fat32.p16(t, i * 2, up);
        }
        return t;
    }
}
