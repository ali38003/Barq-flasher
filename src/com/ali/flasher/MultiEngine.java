package com.ali.flasher;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

import org.tukaani.xz.XZInputStream;

/**
 * Multi-boot (Ventoy-style) layout, MBR:
 *   sector 0        Ventoy boot.img (partition table patched in)
 *   sector 1..      Ventoy core.img (legacy BIOS GRUB core)
 *   partition 1     exFAT "Ventoy" — ISO/IMG files + persistence/*.dat
 *                   + ventoy/ventoy.json (persistence plugin config)
 *   partition 2     32 MiB FAT VTOYEFI — ventoy.disk.img (UEFI loader)
 * Boot files are unmodified Ventoy 1.1.19 (GPL-3.0, see assets NOTICE).
 */
public class MultiEngine {
    public static class Item {
        public Iso9660.Source src;
        public String fileName;
        public long fileSize;
        public long persistenceBytes;   // 0 = none
        public boolean encryptPersistence;
        public char[] pin;              // used only if encryptPersistence
        public String persistenceLabel; // from Detector profile; null = heuristic
        public boolean persistenceConf;
        public String target;           // per-system boot preference (checked vs global)
    }

    /** Advanced multi-boot choices. Auto in the UI resolves to MBR/exFAT/both. */
    public static class Options {
        public String scheme = "MBR";       // MBR | GPT (GPT = UEFI only)
        public String fs = "exFAT";         // exFAT | FAT32 (FAT32: 4GB file limit)
        public String target = "UEFI+BIOS"; // UEFI | BIOS | UEFI+BIOS
        public int clusterKb = 0;           // 0 auto, else 4/8/16/32/64
        public boolean quickFormat = true;  // false = zero data partition first
    }

    public static class BootAssets {
        public byte[] bootImg;                  // 512 bytes
        public InputStream coreImgXz;           // decompressed on the fly
        public InputStream ventoyDiskImgXz;     // decompressed on the fly
    }

    private static final long VTOY_SECTORS = 65536; // 32 MiB

    static final class Plan {
        final List<String> names = new ArrayList<String>();
        final List<Long> sizes = new ArrayList<Long>();
        long total;
    }

    static void checkCancelled(Progress prog) throws IOException {
        if (prog != null && prog.isCancelled()) throw new IOException("cancelled");
    }

    // Count the actual bytes after decompression before either writer can mutate the drive.
    static Plan plan(List<Item> items, List<String> existing, long free, long cluster,
                     boolean fat32, Progress prog) throws IOException {
        if (items == null || items.isEmpty()) throw new IOException("no images selected");
        Plan plan = new Plan();
        List<String> names = new ArrayList<String>(existing);
        byte[] buf = new byte[256 * 1024];
        for (Item item : items) {
            checkCancelled(prog);
            if (item.persistenceBytes < 0 || item.persistenceBytes > free)
                throw new IOException("invalid persistence size");
            if (item.persistenceBytes > 0) {
                // Ext2Image has a 32 MiB minimum and whole 4 KiB blocks.
                long bytes = Math.max(32L << 20, item.persistenceBytes / 4096 * 4096);
                if (item.encryptPersistence) {
                    if (item.pin == null || item.pin.length == 0)
                        throw new IOException("Encrypted persistence needs a PIN");
                    bytes = Math.addExact(bytes, Crypto.HEADER_SIZE + 16L);
                }
                free = reserve(free, bytes, cluster, fat32, item.fileName);
                plan.total += bytes;
            }
            Streams.Opened opened = Streams.openImage(item.src);
            long count = 0;
            try (InputStream in = opened.in) {
                if (opened.innerSize > 0)
                    reserve(free, opened.innerSize, cluster, fat32, item.fileName);
                while (true) {
                    checkCancelled(prog);
                    int n = in.read(buf);
                    if (n < 0) break;
                    if (n == 0) throw new IOException("source stalled");
                    if (n > free - count) throw new IOException("image exceeds available space");
                    count += n;
                    if (fat32 && count > 0xffffffffL)
                        reserve(free, count, cluster, true, item.fileName);
                    if (prog != null) prog.onProgress("multi|" + item.fileName, count, opened.innerSize);
                }
            }
            if (count == 0 || (opened.innerSize >= 0 && opened.innerSize != count))
                throw new IOException("empty image or incorrect length: " + item.fileName);
            free = reserve(free, count, cluster, fat32, item.fileName);
            String name = sanitize(item.fileName);
            if (opened.compression != null) name = stripCompressionExt(name);
            name = uniqueName(name, names);
            names.add(name);
            plan.names.add(name);
            plan.sizes.add(count);
            plan.total += count;
        }
        checkCancelled(prog);
        return plan;
    }

    private static long reserve(long free, long size, long cluster, boolean fat32,
                                String name) throws IOException {
        if (fat32 && size > 0xffffffffL) throw new IOException(S.t(
                "حجم الملف أكبر من حد FAT32، اختر exFAT: " + name,
                "File too large for FAT32, choose exFAT: " + name));
        long padding = (cluster - size % cluster) % cluster;
        if (size > free || padding > free - size) throw new IOException(S.t(
                "المساحة الحرة على الفلاشة لا تكفي", "Not enough free space on the drive"));
        return free - size - padding;
    }

    private interface DataWriter {
        void ensureDir(String dir) throws Exception;
        void addFile(String dir, String name, long size, InputStream in,
                     Progress prog, long[] overall, long overallTotal) throws Exception;
        void addBytes(String dir, String name, byte[] data) throws Exception;
        void finish() throws Exception;
    }

    public static void flashMulti(BlockIO io, List<Item> items, BootAssets assets,
                                  Progress prog) throws Exception {
        flashMulti(io, items, assets, new Options(), prog);
    }

    public static void flashMulti(BlockIO io, List<Item> items, BootAssets assets,
                                  Options opt, Progress prog) throws Exception {
        if (opt == null) opt = new Options();
        boolean gpt = "GPT".equalsIgnoreCase(opt.scheme);
        boolean fat32 = "FAT32".equalsIgnoreCase(opt.fs);
        // GPT has no room for the BIOS core image: UEFI only, honestly.
        boolean wantUefi = gpt || !"BIOS".equalsIgnoreCase(opt.target);
        boolean wantBios = !gpt && !"UEFI".equalsIgnoreCase(opt.target);
        if (io.blockSize() != 512)
            throw new IOException(S.t("الوضع المتعدد يدعم فلاشات 512 بايت للقطاع فقط",
                    "Multi-boot supports 512-byte-sector drives only"));
        long total = io.totalBlocks();
        long p2Start = total - VTOY_SECTORS - (gpt ? 33 : 0); // backup GPT reserve
        p2Start -= p2Start % 8;
        long p1Start = 2048;
        long p1Sectors = p2Start - p1Start;
        if (p1Sectors < 1024 * 1024)
            throw new IOException(S.t("الفلاشة صغيرة على الوضع المتعدد",
                    "Drive too small for multi-boot"));

        long[] overall = new long[1];
        long overhead = VTOY_SECTORS * 512L + 1024 * 1024;
        long capacity = Math.multiplyExact(p1Sectors, 512L);
        // Include allocation-table growth on large drives with small clusters.
        long gib = capacity >> 30;
        long cluster = opt.clusterKb * 1024L;
        if (cluster <= 0) {
            if (fat32) cluster = gib <= 2 ? 2048 : gib <= 8 ? 4096
                    : gib <= 16 ? 8192 : gib <= 32 ? 16384 : 32768;
            else cluster = gib <= 4 ? 4096 : 65536;
        }
        if (fat32) {
            while (cluster > 512 && capacity / cluster < 65525) cluster /= 2;
        }
        long metadata = Math.max(overhead, (capacity / cluster) * (fat32 ? 8 : 5) + (1L << 20));
        Plan plan = plan(items, new ArrayList<String>(), capacity - metadata, cluster, fat32, prog);
        long overallTotal = overhead + plan.total;

        if (!opt.quickFormat) zeroRangeProgress(io, p1Start, p1Sectors, prog);
        final DataWriter writer;
        if (fat32) {
            Fat32.Layout layout = Fat32.formatAt(io, p1Start, p1Sectors, "Ventoy",
                    opt.clusterKb, null);
            final Fat32.Writer fw = new Fat32.Writer(io, layout);
            writer = new DataWriter() {
                public void ensureDir(String dir) throws Exception { fw.ensureDir(dir); }
                public void addFile(String dir, String name, long size, InputStream in,
                        final Progress prog, long[] overall, long overallTotal) throws Exception {
                    String path = dir == null || dir.isEmpty() ? name : dir + "/" + name;
                    Progress wrap = prog == null ? null : new Progress() {
                        public void onProgress(String ph, long d, long t) {
                            prog.onProgress("multi|" + name, d, t);
                        }
                        public boolean isCancelled() { return prog.isCancelled(); }
                    };
                    fw.addFile(path, size, in, wrap, overall, overallTotal);
                }
                public void addBytes(String dir, String name, byte[] data) throws Exception {
                    String path = dir == null || dir.isEmpty() ? name : dir + "/" + name;
                    long[] dummy = new long[1];
                    fw.addFile(path, data.length, new ByteArrayInputStream(data),
                            null, dummy, data.length);
                }
                public void finish() throws Exception { fw.finish(); }
            };
        } else {
            final ExFatWriter ew = new ExFatWriter(io, p1Start, p1Sectors, "Ventoy",
                    opt.clusterKb);
            writer = new DataWriter() {
                public void ensureDir(String dir) throws Exception { ew.ensureDir(dir); }
                public void addFile(String dir, String name, long size, InputStream in,
                        Progress prog, long[] overall, long overallTotal) throws Exception {
                    ew.addFile(dir, name, size, in, prog, overall, overallTotal);
                }
                public void addBytes(String dir, String name, byte[] data) throws Exception {
                    ew.addBytes(dir, name, data);
                }
                public void finish() throws Exception { ew.finish(); }
            };
        }
        StringBuilder json = new StringBuilder();
        boolean anyPersistence = false;

        for (int i = 0; i < items.size(); i++) {
            Item it = items.get(i);
            String outName = plan.names.get(i);
            checkCancelled(prog);
            try (InputStream in = Streams.openImage(it.src).in) {
                checkCancelled(prog);
                writer.addFile("", outName, plan.sizes.get(i), in, prog, overall, overallTotal);
                if (in.read() != -1) throw new IOException("image grew during copy: " + outName);
            }
            if (it.persistenceBytes > 0) {
                writer.ensureDir("persistence");
                String base = outName.replaceAll("\\.[^.]+$", "");
                boolean debian = isDebianFamily(outName);
                String lbl = it.persistenceLabel != null && !it.persistenceLabel.isEmpty()
                        ? it.persistenceLabel : (debian ? "persistence" : "casper-rw");
                boolean conf = it.persistenceLabel != null ? it.persistenceConf : debian;
                Ext2Image ext2 = new Ext2Image(it.persistenceBytes, lbl, conf);
                if (it.encryptPersistence) {
                    if (it.pin == null || it.pin.length == 0)
                        throw new IOException(S.t("تشفير الحفظ يحتاج رقمًا سريًا",
                                "Encrypted persistence needs a PIN"));
                    Crypto.EncryptingStream enc =
                            new Crypto.EncryptingStream(ext2, ext2.size(), it.pin);
                    writer.addFile("persistence", base + ".dat.enc", enc.totalSize,
                            enc, prog, overall, overallTotal);
                    enc.close();
                    // Encrypted backend cannot boot until decrypted in the app;
                    // deliberately not registered in ventoy.json.
                } else {
                    writer.addFile("persistence", base + ".dat", ext2.size(),
                            ext2, prog, overall, overallTotal);
                    ext2.close();
                    if (!anyPersistence) {
                        json.append("{\n    \"persistence\": [\n");
                        anyPersistence = true;
                    } else {
                        json.append(",\n");
                    }
                    json.append("        { \"image\": \"/").append(outName)
                        .append("\", \"backend\": \"/persistence/").append(base)
                        .append(".dat\" }");
                }
            }
        }
        if (anyPersistence) {
            json.append("\n    ]\n}\n");
            writer.ensureDir("ventoy");
            writer.addBytes("ventoy", "ventoy.json", json.toString().getBytes("UTF-8"));
        }
        writer.finish();

        // Commit phase: EFI partition, BIOS core, partition table — written
        // last so an interrupted job never leaves a half-bootable drive.
        if (wantUefi) {
            writeStream(io, p2Start, new XZInputStream(assets.ventoyDiskImgXz),
                    VTOY_SECTORS * 512L, prog, overall, overallTotal, "VTOYEFI");
        } else {
            zeroRange(io, p2Start, 2048); // invalidate any old VTOYEFI
        }
        if (wantBios) {
            writeStream(io, 1, new XZInputStream(assets.coreImgXz),
                    2047L * 512L, prog, overall, overallTotal, "core");
        } else if (!gpt) {
            zeroRange(io, 1, 2047); // no BIOS core: UEFI-only drive
        }
        if (gpt) {
            writeGpt(io, total, p1Start, p1Sectors, p2Start);
        } else {
            byte[] mbr = new byte[512];
            if (wantBios)
                System.arraycopy(assets.bootImg, 0, mbr, 0,
                        Math.min(512, assets.bootImg.length));
            partitionEntry(mbr, 446, true, 0x07, p1Start, p1Sectors);
            partitionEntry(mbr, 462, false, 0xEF, p2Start, VTOY_SECTORS);
            for (int e = 478; e < 510; e++) mbr[e] = 0;
            Fat32.putDiskSignature(mbr);
            mbr[510] = 0x55; mbr[511] = (byte) 0xAA;
            io.write(0, mbr, 0, 512);
        }
        io.sync();
        if (prog != null) prog.onProgress("multi", overallTotal, overallTotal);
    }

    private static void zeroRangeProgress(BlockIO io, long lba, long sectors,
                                          Progress prog) throws Exception {
        byte[] zero = new byte[256 * 1024];
        long done = 0;
        while (done < sectors) {
            int secs = (int) Math.min(sectors - done, zero.length / 512);
            io.write(lba + done, zero, 0, secs * 512);
            done += secs;
            if (prog != null) {
                if (prog.isCancelled()) throw new IOException("cancelled");
                prog.onProgress("fullformat", done * 512L, sectors * 512L);
            }
        }
        io.sync();
    }

    private static void zeroRange(BlockIO io, long lba, long sectors) throws IOException {
        byte[] zero = new byte[256 * 1024];
        long done = 0;
        while (done < sectors) {
            int secs = (int) Math.min(sectors - done, zero.length / 512);
            io.write(lba + done, zero, 0, secs * 512);
            done += secs;
        }
    }

    /** GPT with Ventoy data partition + EFI system partition, UEFI only. */
    private static void writeGpt(BlockIO io, long total, long p1Start, long p1Sectors,
                                 long p2Start) throws IOException {
        int entrySectors = 32; // 128 entries x 128 bytes / 512
        byte[] entries = new byte[entrySectors * 512];
        // Partition 1: Microsoft Basic Data, name "Ventoy"
        System.arraycopy(Fat32.guid("EBD0A0A2-B9E5-4433-87C0-68B6B72699C7"),
                0, entries, 0, 16);
        System.arraycopy(Fat32.guid(java.util.UUID.randomUUID().toString()),
                0, entries, 16, 16);
        Fat32.p64(entries, 32, p1Start);
        Fat32.p64(entries, 40, p1Start + p1Sectors - 1);
        String n1 = "Ventoy";
        for (int i = 0; i < n1.length(); i++) Fat32.p16(entries, 56 + i * 2, n1.charAt(i));
        // Partition 2: EFI System Partition, name "VTOYEFI"
        System.arraycopy(Fat32.guid("C12A7328-F81F-11D2-BA4B-00A0C93EC93B"),
                0, entries, 128, 16);
        System.arraycopy(Fat32.guid(java.util.UUID.randomUUID().toString()),
                0, entries, 144, 16);
        Fat32.p64(entries, 160, p2Start);
        Fat32.p64(entries, 168, p2Start + VTOY_SECTORS - 1);
        String n2 = "VTOYEFI";
        for (int i = 0; i < n2.length(); i++) Fat32.p16(entries, 184 + i * 2, n2.charAt(i));
        java.util.zip.CRC32 crc = new java.util.zip.CRC32();
        crc.update(entries, 0, 128 * 128);
        long entriesCrc = crc.getValue();

        // Protective MBR (no boot code: GPT drives here boot UEFI only)
        byte[] mbr = new byte[512];
        mbr[446 + 1] = 0x00; mbr[446 + 2] = 0x02; mbr[446 + 3] = 0x00;
        mbr[446 + 4] = (byte) 0xEE;
        mbr[446 + 5] = (byte) 0xFE; mbr[446 + 6] = (byte) 0xFF; mbr[446 + 7] = (byte) 0xFF;
        Fat32.p32(mbr, 446 + 8, 1);
        Fat32.p32(mbr, 446 + 12, Math.min(total - 1, 0xFFFFFFFFL));
        Fat32.putDiskSignature(mbr);
        mbr[510] = 0x55; mbr[511] = (byte) 0xAA;
        io.write(0, mbr, 0, 512);

        byte[] diskGuid = Fat32.guid(java.util.UUID.randomUUID().toString());
        byte[] header = gptHeader(1, total - 1, 2, total, entrySectors, entriesCrc, diskGuid);
        io.write(1, header, 0, 512);
        io.write(2, entries, 0, entries.length);
        long backupEntriesLba = total - 1 - entrySectors;
        byte[] backup = gptHeader(total - 1, 1, backupEntriesLba, total,
                entrySectors, entriesCrc, diskGuid);
        io.write(backupEntriesLba, entries, 0, entries.length);
        io.write(total - 1, backup, 0, 512);
    }

    private static byte[] gptHeader(long myLba, long altLba, long entriesLba,
                                    long total, int entrySectors, long entriesCrc, byte[] diskGuid) {
        byte[] h = new byte[512];
        Fat32.pStr(h, 0, "EFI PART", 8);
        Fat32.p32(h, 8, 0x00010000);
        Fat32.p32(h, 12, 92);
        Fat32.p64(h, 24, myLba);
        Fat32.p64(h, 32, altLba);
        Fat32.p64(h, 40, 2 + entrySectors);
        Fat32.p64(h, 48, total - 2 - entrySectors);
        System.arraycopy(diskGuid, 0, h, 56, diskGuid.length);
        Fat32.p64(h, 72, entriesLba);
        Fat32.p32(h, 80, 128);
        Fat32.p32(h, 84, 128);
        Fat32.p32(h, 88, entriesCrc);
        java.util.zip.CRC32 crc = new java.util.zip.CRC32();
        crc.update(h, 0, 92);
        Fat32.p32(h, 16, crc.getValue());
        return h;
    }

    private static void partitionEntry(byte[] mbr, int e, boolean boot, int type,
                                       long start, long sectors) {
        mbr[e] = (byte) (boot ? 0x80 : 0x00);
        mbr[e + 1] = 0x00; mbr[e + 2] = 0x02; mbr[e + 3] = 0x00;
        mbr[e + 4] = (byte) type;
        mbr[e + 5] = (byte) 0xFE; mbr[e + 6] = (byte) 0xFF; mbr[e + 7] = (byte) 0xFF;
        Fat32.p32(mbr, e + 8, start);
        Fat32.p32(mbr, e + 12, Math.min(sectors, 0xFFFFFFFFL));
    }

    private static void writeStream(BlockIO io, long lba, InputStream in, long maxBytes,
                                    Progress prog, long[] overall, long overallTotal,
                                    String name) throws Exception {
        byte[] buf = new byte[256 * 1024];
        long done = 0;
        int r;
        while ((r = in.read(buf)) >= 0) {
            if (done + r > maxBytes) throw new IOException(name + " larger than expected");
            int padded = r;
            if (padded % 512 != 0) {
                padded += 512 - (padded % 512);
                for (int i = r; i < padded; i++) buf[i] = 0;
            }
            io.write(lba, buf, 0, padded);
            lba += padded / 512;
            done += r;
            overall[0] += r;
            if (prog != null) {
                if (prog.isCancelled()) throw new IOException("cancelled");
                prog.onProgress("multi|" + name, overall[0], overallTotal);
            }
        }
        in.close();
    }

    static boolean isDebianFamily(String name) {
        String n = name.toLowerCase();
        return n.contains("debian") || n.contains("kodachi") || n.contains("kali")
                || n.contains("tails") || n.contains("mx-") || n.contains("antix");
    }

    static String sanitize(String name) {
        if (name == null || name.isEmpty()) return "image.iso";
        String n = name.replaceAll("[\\\\/:*?\"<>|]", "_");
        return n.length() > 100 ? n.substring(n.length() - 100) : n;
    }

    private static boolean containsName(List<String> names, String candidate) {
        for (String name : names) if (name.equalsIgnoreCase(candidate)) return true;
        return false;
    }

    static String uniqueName(String name, List<String> existing) {
        String candidate = name;
        int i = 2;
        while (containsName(existing, candidate)) {
            int dot = name.lastIndexOf('.');
            candidate = dot > 0 ? name.substring(0, dot) + "-" + i + name.substring(dot)
                    : name + "-" + i;
            i++;
        }
        return candidate;
    }

    static String stripCompressionExt(String name) {
        String n = name;
        String[] exts = {".gz", ".xz", ".bz2", ".zip", ".lz4", ".tar"};
        for (String e : exts)
            if (n.toLowerCase().endsWith(e)) n = n.substring(0, n.length() - e.length());
        if (!n.toLowerCase().endsWith(".iso") && !n.toLowerCase().endsWith(".img"))
            n += ".img";
        return n;
    }
}
