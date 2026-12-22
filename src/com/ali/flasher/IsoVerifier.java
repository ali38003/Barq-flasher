package com.ali.flasher;

import java.io.IOException;
import java.io.InputStream;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;

/** One-shot readback of the two filesystem layouts produced by the ISO writers. */
final class IsoVerifier {
    private static final class Expected {
        final long size;
        byte[] hash;
        Expected(long size) { this.size = size; }
    }

    private static MessageDigest sha() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException e) { throw new AssertionError(e); }
    }

    private final Map<String, Expected> pending = new HashMap<String, Expected>();
    private long total, done;

    // Track the bytes consumed by the writer, including any rewritten boot configs.
    InputStream track(String path, long size, InputStream source) throws IOException {
        String key = Fat32.Writer.normalize(path);
        final Expected item = new Expected(size);
        if (pending.put(key, item) != null)
            throw new IOException("duplicate ISO path: " + key);
        total += size;
        return new DigestInputStream(source, sha()) {
            public void close() throws IOException {
                if (item.hash == null) item.hash = getMessageDigest().digest();
                super.close();
            }
        };
    }

    private static long number(byte[] data, int offset, int count) {
        long n = 0;
        while (count > 0) n = (n << 8) | (data[offset + --count] & 255);
        return n;
    }

    private static void check(boolean ok, String path) throws IOException {
        if (!ok) throw new IOException("verify failed: " + path);
    }

    private static final class Directory {
        final String path;
        final long first;
        Directory(String path, long first) { this.path = path; this.first = first; }
    }

    private final ArrayDeque<Directory> directories = new ArrayDeque<Directory>();
    private final HashSet<Long> visited = new HashSet<Long>();
    private BlockIO io;
    private Progress progress;
    private boolean exfat;
    private int bps, spc;
    private long heap, fat, end, cached = -1;
    private byte[] sector, buffer, mirror;

    // Never bypass a broken partition map by blindly seeking to PART_START.
    private long partitionEnd(long base) throws IOException {
        io.read(0, sector, 0, bps);
        check(number(sector,510,2) == 0xaa55, "MBR signature");
        int type = sector[450] & 255;
        if (type != 0xee) {
            check(type == (exfat ? 7 : 12) && number(sector,454,4) == base, "MBR partition");
            return base + number(sector,458,4);
        }
        check(number(sector,454,4) == 1 && number(sector,458,4) ==
                Math.min(0xffffffffL, io.totalBlocks()-1), "protective MBR");
        io.read(1, sector, 0, bps);
        check("EFI PART".equals(new String(sector,0,8,"US-ASCII"))
                && number(sector,12,4) == 92 && number(sector,24,8) == 1
                && number(sector,32,8) == io.totalBlocks()-1
                && number(sector,72,8) == 2 && number(sector,80,4) == 128
                && number(sector,84,4) == 128, "GPT header");
        java.util.zip.CRC32 crc = new java.util.zip.CRC32();
        long expected = number(sector,16,4);
        java.util.Arrays.fill(sector,16,20,(byte)0);
        crc.update(sector,0,92);
        check(crc.getValue() == expected, "GPT header checksum");
        byte[] entries = new byte[128 * 128];
        io.read(2, entries, 0, entries.length);
        crc.reset();
        crc.update(entries);
        check(crc.getValue() == number(sector,88,4), "GPT entries checksum");
        long tail = io.totalBlocks() - 1;
        long table = tail - entries.length / bps;
        byte[] backup = new byte[bps];
        io.read(tail, backup, 0, bps);
        long backupCrc = number(backup,16,4);
        java.util.Arrays.fill(backup,16,20,(byte)0);
        crc.reset();
        crc.update(backup,0,92);
        check(crc.getValue() == backupCrc, "GPT backup checksum");
        byte[] expectedBackup = sector.clone();
        Fat32.p64(expectedBackup,24,tail);
        Fat32.p64(expectedBackup,32,1);
        Fat32.p64(expectedBackup,72,table);
        check(java.util.Arrays.equals(expectedBackup, backup), "GPT backup header");
        byte[] mirrorEntries = new byte[entries.length];
        io.read(table, mirrorEntries, 0, mirrorEntries.length);
        check(java.util.Arrays.equals(entries, mirrorEntries), "GPT backup entries");
        long last = number(entries,40,8);
        check(number(entries,32,8) == base && base >= number(sector,40,8)
                && last >= base && last <= number(sector,48,8), "GPT partition");
        return last + 1;
    }

    void verify(BlockIO device, boolean isExfat, Progress callback) throws IOException {
        io = device;
        progress = callback;
        exfat = isExfat;
        bps = io.blockSize();
        io.sync();
        long base = Fat32.PART_START;
        sector = new byte[bps];
        long limit = partitionEnd(base);
        io.read(base, sector, 0, bps);
        String fs = exfat ? "EXFAT" : "FAT32";
        check(fs.equals(new String(sector, exfat ? 3 : 82, 5, "US-ASCII"))
                && number(sector, 510, 2) == 0xaa55, fs + " boot sector");
        long root;
        if (exfat) {
            check(bps == 512 && sector[108] == 9 && (sector[109] & 255) <= 7, fs);
            spc = 1 << sector[109];
            heap = base + number(sector, 88, 4);
            end = base + number(sector, 72, 8);
            root = number(sector, 96, 4);
        } else {
            check(number(sector, 11, 2) == bps && sector[16] == 2, fs);
            spc = sector[13] & 255;
            mirror = new byte[bps];
            fat = base + number(sector, 14, 2);
            heap = fat + 2 * number(sector, 36, 4);
            end = base + number(sector, 32, 4);
            root = number(sector, 44, 4);
        }
        check(spc > 0 && (spc & (spc - 1)) == 0 && spc * bps <= 65536
                && heap > base && end > heap && end == limit && end <= io.totalBlocks(), fs + " layout");
        buffer = new byte[spc * bps];
        directories.add(new Directory("", root));
        if (progress != null) progress.onProgress("verify", 0, total);
        while (!directories.isEmpty()) {
            Directory d = directories.remove();
            if (exfat) exfatDirectory(d);
            else fatDirectory(d);
        }
        if (!pending.isEmpty()) throw new IOException("verify missing: " + pending.keySet().iterator().next());
        if (progress != null) progress.onProgress("verify", total, total);
    }

    private void readCluster(long cluster, byte[] output, String path) throws IOException {
        if (progress != null && progress.isCancelled()) throw new IOException("cancelled");
        check(cluster >= 2 && cluster - 2 < (end - heap) / spc, path + " cluster");
        io.read(heap + (cluster - 2) * spc, output, 0, output.length);
    }

    private long next(long cluster) throws IOException {
        long lba = fat + cluster * 4 / bps;
        check(lba < fat + (heap - fat) / 2, "FAT bounds");
        if (cached != lba) {
            io.read(lba, sector, 0, bps);
            io.read(lba + (heap - fat) / 2, mirror, 0, bps);
            check(java.util.Arrays.equals(sector, mirror), "FAT mirror");
            cached = lba;
        }
        long value = number(sector, (int)(cluster * 4 % bps), 4) & 0x0fffffffL;
        return value >= 0x0ffffff8L ? -1 : value;
    }

    private void entry(Directory parent, String name, boolean dir, long cluster, long size)
            throws IOException {
        check(!name.isEmpty() && name.indexOf('/') < 0 && name.indexOf('\\') < 0, parent.path);
        String path = parent.path + name;
        if (dir) {
            directories.add(new Directory(path + "/", cluster));
            return;
        }
        Expected expected = pending.remove(path);
        check(expected != null && expected.size == size && expected.hash != null, path);
        MessageDigest digest = sha();
        while (size > 0) {
            readCluster(cluster, buffer, path);
            int bytes = (int)Math.min(size, buffer.length);
            digest.update(buffer, 0, bytes);
            size -= bytes;
            done += bytes;
            cluster = exfat ? cluster + 1 : next(cluster);
            if (!exfat) check((size == 0) == (cluster == -1), path + " chain");
            if (progress != null && done < total) progress.onProgress("verify", done, total);
        }
        check(MessageDigest.isEqual(digest.digest(), expected.hash), path + " SHA-256");
    }

    private static final int[] LFN = {1,3,5,7,9,14,16,18,20,22,24,28,30};

    private void fatDirectory(Directory d) throws IOException {
        byte[] data = new byte[buffer.length];
        String name = "";
        int remaining = 0, checksum = -1;
        for (long c = d.first; c != -1; c = next(c)) {
            check(visited.add(c), d.path + " directory cycle");
            readCluster(c, data, d.path);
            for (int p = 0; p < data.length; p += 32) {
                int first = data[p] & 255, attr = data[p+11] & 255;
                if (first == 0) {
                    check(next(c) == -1, d.path + " directory chain");
                    return;
                }
                if (attr == 15) {
                    if ((first & 64) != 0) {
                        check(name.isEmpty(), d.path);
                        remaining = first & 63;
                        checksum = data[p+13] & 255;
                    }
                    check(remaining > 0 && remaining <= 20 && (first & 63) == remaining--
                            && checksum == (data[p+13] & 255), d.path + " long name");
                    StringBuilder part = new StringBuilder();
                    for (int offset : LFN) {
                        char ch = (char)number(data, p+offset, 2);
                        if (ch == 0 || ch == 0xffff) break;
                        part.append(ch);
                    }
                    name = part.toString() + name;
                    continue;
                }
                if (first == '.' || (attr & 8) != 0) continue;
                check(remaining == 0, d.path);
                if (name.isEmpty()) {
                    name = new String(data, p, 8, "US-ASCII").trim();
                    String ext = new String(data, p+8, 3, "US-ASCII").trim();
                    if (!ext.isEmpty()) name += "." + ext;
                } else {
                    int sum = 0;
                    for (int i = 0; i < 11; i++)
                        sum = (((sum & 1) << 7) + (sum >> 1) + data[p+i]) & 255;
                    check(checksum == sum, d.path + name);
                }
                entry(d, name, (attr & 16) != 0, (number(data,p+20,2) << 16)
                        | number(data,p+26,2), number(data,p+28,4));
                name = "";
            }
        }
    }

    // ExFatWriter emits one cluster per directory and contiguous NoFatChain files.
    private void exfatDirectory(Directory d) throws IOException {
        check(visited.add(d.first), d.path + " directory cycle");
        byte[] data = new byte[buffer.length];
        readCluster(d.first, data, d.path);
        for (int p = 0; p < data.length && data[p] != 0; p += 32) {
            if ((data[p] & 255) != 0x85) continue;
            int count = data[p+1] & 255;
            int limit = p + (count+1)*32;
            check(count >= 2 && limit <= data.length && (data[p+32] & 255) == 0xc0
                    && data[p+33] == 3, d.path + " exFAT entry");
            int sum = 0;
            for (int i = p; i < limit; i++) {
                if (i == p+2 || i == p+3) continue;
                sum = (((sum & 1) << 15) + (sum >> 1) + (data[i] & 255)) & 65535;
            }
            check(sum == number(data,p+2,2), d.path + " entry checksum");
            int length = data[p+35] & 255;
            check(count == 1 + (length+14)/15, d.path);
            StringBuilder name = new StringBuilder();
            for (int i = 0; i < length; i++) {
                int base = p+64+32*(i/15);
                check((data[base] & 255) == 0xc1, d.path);
                name.append((char)number(data,base+2+2*(i%15),2));
            }
            long size = number(data,p+56,8);
            check(size == number(data,p+40,8), d.path + name);
            entry(d, name.toString(), (data[p+4] & 16) != 0, number(data,p+52,4), size);
            p = limit - 32;
        }
    }
}
