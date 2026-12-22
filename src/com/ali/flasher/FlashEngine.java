package com.ali.flasher;

import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.List;

/** The actual flashing jobs. Runs on a background thread inside FlashService. */
public class FlashEngine {
    public static class Options {
        public String mode = Detector.MODE_RAW; // raw | windows
        public boolean gpt = false;
        public String scheme = "MBR";           // MBR | GPT (kept in sync with gpt)
        public String fs = "FAT32";             // FAT32 | exFAT (windows/format modes)
        public String target = "UEFI+BIOS";     // UEFI | BIOS | UEFI+BIOS
        public boolean verify = true;
        public String label = "ALI FLASH";
        public int clusterKb = 0;       // 0 auto, else 4/8/16/32/64
        public boolean quickFormat = true; // false = zero whole drive first
        public long persistenceBytes = 0;  // ISO mode: ext2 persistence partition
        public String persistenceLabel = "casper-rw";
        public boolean persistenceConf = false;
        /** Raw mode: bytes already written by a previous run; skip them in
         *  the image (hashing as we go) and continue from that offset. */
        public long resumeFromBytes = 0;
        String resumeDigest;
        NtfsVolume.Assets assets;
    }

    public static String sha256OfImage(Iso9660.Source src, Progress prog) throws Exception {
        Streams.Opened o = Streams.openImage(src);
        try (InputStream in = o.in) {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[256 * 1024];
            long done = 0;
            int r;
            while ((r = in.read(buf)) >= 0) {
                checkCancelled(prog);
                md.update(buf, 0, r);
                done += r;
                if (prog != null) prog.onProgress("hash", done, o.innerSize);
            }
            return hex(md.digest());
        }
    }

    /** Full format: zero the whole drive (slow; only when quick is off). */
    public static void zeroWholeDrive(BlockIO io, Progress prog) throws Exception {
        int bs = io.blockSize();
        long total = checkedCapacity(io);
        byte[] zero = new byte[256 * 1024];
        long done = 0, lba = 0;
        while (done < total) {
            checkCancelled(prog);
            int want = (int) Math.min(zero.length, total - done);
            int padded = want % bs == 0 ? want : want + bs - want % bs;
            io.write(lba, zero, 0, Math.min(padded, zero.length));
            lba += padded / bs;
            done += want;
            if (prog != null) {
                if (prog.isCancelled()) throw new IOException("cancelled");
                prog.onProgress("fullformat", done, total);
            }
        }
        io.sync();
    }

    public static void flashRaw(BlockIO io, Iso9660.Source src, Options opt, Progress prog)
            throws Exception {
        long capacity = checkedCapacity(io);
        int bs = io.blockSize();
        int chunk = 256 * 1024;
        byte[] buf = new byte[chunk];
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        // Validate the decoded stream, including archive checksums, before erasing.
        Streams.Opened scan = Streams.openImage(src);
        long length = 0;
        try (InputStream in = scan.in) {
            if (scan.innerSize > capacity) throw new IOException("image larger than drive");
            int n;
            while ((n = in.read(buf)) != -1) {
                checkCancelled(prog);
                if (n == 0) throw new IOException("source stalled");
                if (n > capacity - length) throw new IOException("image larger than drive");
                md.update(buf, 0, n);
                length += n;
                if (prog != null) prog.onProgress("hash", length, scan.innerSize);
            }
        }
        if (length == 0 || (scan.innerSize >= 0 && length != scan.innerSize))
            throw new IOException("empty image or incorrect source length");
        if (opt.resumeFromBytes < 0 || opt.resumeFromBytes > length ||
                opt.resumeFromBytes % bs != 0 && opt.resumeFromBytes != length)
            throw new IOException("invalid resume offset");
        byte[] expected = md.digest();
        String digest = hex(expected);
        if (opt.resumeFromBytes > 0 && opt.resumeDigest != null && !digest.equals(opt.resumeDigest))
            throw new IOException("resume source changed");
        opt.resumeDigest = digest;
        long resume = opt.resumeFromBytes;
        byte[] previous = resume > 0 ? new byte[chunk] : null;
        try (InputStream in = Streams.openImage(src).in) {
            long written = 0;
            while (written < length) {
                checkCancelled(prog);
                boolean compare = written < resume;
                int n = (int) Math.min(chunk, (compare ? resume : length) - written);
                int padded = (n + bs - 1) / bs * bs;
                for (int off = 0; off < n;) {
                    int r = in.read(buf, off, n - off);
                    if (r <= 0) throw new IOException("image changed during write");
                    off += r;
                }
                md.update(buf, 0, n);
                if (written + n == length &&
                        (in.read() != -1 || !MessageDigest.isEqual(expected, md.digest())))
                    throw new IOException("image changed during write");
                checkCancelled(prog);
                if (compare) {
                    io.read(written / bs, previous, 0, padded);
                    for (int k = 0; k < n; k++)
                        if (previous[k] != buf[k]) throw new IOException("resume data mismatch");
                } else {
                    if (written == 0 && !opt.quickFormat) zeroWholeDrive(io, prog);
                    checkCancelled(prog);
                    java.util.Arrays.fill(buf, n, padded, (byte) 0);
                    io.write(written / bs, buf, 0, padded);
                }
                written += n;
                if (prog != null) prog.onProgress(compare ? "resume" : "write", written, length);
            }
        }
        io.sync();
        if (opt.verify) verifyRaw(io, length, expected, prog);
    }

    private static void checkCancelled(Progress prog) throws IOException {
        if (prog != null && prog.isCancelled()) throw new IOException("cancelled");
    }

    private static long checkedCapacity(BlockIO io) throws IOException {
        int bs = io.blockSize();
        long blocks = io.totalBlocks();
        if ((bs != 512 && bs != 4096) || blocks <= 0 || blocks > Long.MAX_VALUE / bs)
            throw new IOException("unsupported drive geometry");
        return blocks * bs;
    }

    private static void verifyRaw(BlockIO io, long bytes, byte[] expectedHash, Progress prog)
            throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        int bs = io.blockSize();
        int chunkBytes = 256 * 1024;
        chunkBytes -= chunkBytes % bs;
        byte[] buf = new byte[chunkBytes];
        long done = 0;
        long lba = 0;
        while (done < bytes) {
            int want = (int) Math.min(chunkBytes, bytes - done);
            int padded = want;
            if (padded % bs != 0) padded += bs - (padded % bs);
            io.read(lba, buf, 0, padded);
            md.update(buf, 0, want);
            lba += padded / bs;
            done += want;
            if (prog != null) {
                if (prog.isCancelled()) throw new IOException("cancelled");
                prog.onProgress("verify", done, bytes);
            }
        }
        if (!MessageDigest.isEqual(md.digest(), expectedHash))
            throw new IOException("verify failed: data on drive differs from image");
    }

    /** ISO file-copy mode (ISOHybrid ISO choice; also Windows UEFI mode):
     *  FAT32/exFAT format + extract ISO files, optional ext2 persistence
     *  partition with boot-config persistence parameter. */
    public static void flashIsoFiles(BlockIO io, Iso9660.Source src, Options opt,
                                     Progress prog) throws Exception {
        flashWindows(io, src, opt, prog);
    }
    public static void flashWindows(BlockIO io, Iso9660.Source src, Options opt, Progress prog)
            throws Exception {
        // If compressed, we cannot random-access the ISO; require plain ISO here.
        byte[] head = Iso9660.readAt(src, 0, 512);
        if (head != null && Streams.sniffCompression(head) != null)
            throw new IOException(S.t(
                    "وضع ISO/ويندوز يحتاج ملف ISO غير مضغوط لنسخ ملفاته؛ المضغوط يشتغل بوضع DD.",
                    "ISO/Windows mode needs a plain uncompressed ISO to copy its files; compressed images work in DD mode."));
        List<Iso9660.Entry> entries = Iso9660.list(src);
        SwmPreflight.validate(src, entries);
        BootReport report = BootReport.scan(src, entries);
        if (report.failed != 0) throw new IOException(report.text(S.ar));
        long capacity = checkedCapacity(io);
        checkCancelled(prog);
        long total = 0;
        boolean hasEfiBoot = false;
        boolean exfat = "exFAT".equalsIgnoreCase(opt.fs);
        boolean ntfs = "NTFS".equalsIgnoreCase(opt.fs);
        if (!ntfs && !exfat) entries = WimSplit.prepare(src, entries);
        if (io.blockSize() != 512 && (exfat || opt.persistenceBytes > 0))
            throw new IOException("exFAT ISO and persistence need 512-byte sectors");
        if (opt.persistenceBytes < 0 || opt.persistenceBytes > capacity ||
                opt.persistenceBytes % 512 != 0) throw new IOException("invalid persistence size");
        java.util.Set<String> paths = new java.util.HashSet<>();
        for (Iso9660.Entry e : entries) {
            if (!paths.add(e.path.toLowerCase(java.util.Locale.ROOT)))
                throw new IOException("duplicate ISO path: " + e.path);
            if (!e.dir) {
                if (e.size > capacity - total) throw new IOException("drive too small for ISO");
                if (!exfat && !ntfs && e.size > 0xFFFFFFFFL)
                    throw new IOException(e.path + " (" + e.size + " bytes) " + S.t(
                            "يتجاوز حد FAT32. استخدم أجزاء SWM جاهزة لملف install.wim.",
                            "exceeds FAT32 limit. For install.wim use pre-split SWM files."));
                total += e.size;
                if (Detector.isEfiLoader(e.path))
                    hasEfiBoot = true;
            }
        }
        if (Detector.MODE_WINDOWS.equals(opt.mode) && !hasEfiBoot)
            throw new IOException(S.t("صورة ويندوز تفتقد ملف إقلاع UEFI", "Windows image lacks a UEFI loader"));
        if (ntfs) {
            if (!hasEfiBoot) throw new IOException("Windows UEFI bootloader required");
            NtfsSetup.install(io, new LayoutProbe(io), src, entries, opt, prog);
            return;
        }
        if (total == 0) throw new IOException("ISO has no usable files");
        if (total > capacity - opt.persistenceBytes - 64L * 1024 * 1024)
            throw new IOException("drive too small for ISO files + persistence");
        checkCancelled(prog);
        // Exercise allocation, directory limits and source reads on a discard-only
        // device first. The same filesystem code accounts for patched boot files.
        LayoutProbe probe = new LayoutProbe(io);
        Progress scanning = prog == null ? null : new Progress() {
            long previous;
            public boolean isCancelled() { return prog.isCancelled(); }
            public void onProgress(String phase, long done, long size) {
                if (done - previous >= 1024 * 1024 || done == size) {
                    previous = done;
                    prog.onProgress("hash", done, size);
                }
            }
        };
        copyIso(probe, src, opt, scanning, entries, total, exfat, null);
        checkCancelled(prog);
        if (probe.totalBlocks() != io.totalBlocks() || probe.blockSize() != io.blockSize())
            throw new IOException("drive geometry changed");
        if (!opt.quickFormat) zeroWholeDrive(io, prog);
        if (prog != null) prog.onProgress("format", 0, 1);
        IsoVerifier verifier = opt.verify ? new IsoVerifier() : null;
        copyIso(io, src, opt, prog, entries, total, exfat, verifier);
        if (!hasEfiBoot && prog != null)
            prog.onProgress("warn-no-efi", total, total);
        io.sync();
        if (verifier != null) verifier.verify(io, exfat, prog);
    }

    private static void copyIso(BlockIO io, Iso9660.Source src, Options opt, Progress prog,
            List<Iso9660.Entry> entries, long total, boolean exfat, IsoVerifier verifier)
            throws Exception {
        long[] done = new long[1];
        if (exfat) {
            // User chose exFAT (e.g. install.wim > 4GB). Honest limit: many
            // UEFI firmwares cannot boot exFAT; the UI warns before flashing.
            long[] parts = opt.persistenceBytes > 0
                    ? Fat32.writeTwoPartitionTable(io, opt.gpt, 0x07, opt.label,
                            opt.persistenceLabel,
                            opt.persistenceBytes / 512)
                    : null;
            long partSectors = parts != null ? parts[1]
                    : Fat32.writePartitionTable(io, opt.gpt, 0x07, opt.label);
            ExFatWriter writer = new ExFatWriter(io, Fat32.PART_START,
                    partSectors, opt.label, opt.clusterKb);
            for (Iso9660.Entry e : entries) {
                checkCancelled(prog);
                if (e.dir) {
                    writer.ensureDir(e.path);
                } else {
                    int slash = e.path.lastIndexOf('/');
                    String dir = slash < 0 ? "" : e.path.substring(0, slash);
                    String name = slash < 0 ? e.path : e.path.substring(slash + 1);
                    InputStream in = entryStream(src, e, opt);
                    try {
                        long size = entrySize(e, opt, in);
                        if (verifier != null) in = verifier.track(e.path, size, in);
                        writer.addFile(dir, name, size, in,
                                prog, done, total);
                    } finally {
                        in.close();
                    }
                }
            }
            writer.finish();
            if (parts != null && !(io instanceof LayoutProbe)) writePersistence(io, parts[2], parts[3], opt, prog);
        } else {
            Fat32.Layout layout;
            long[] parts = null;
            if (opt.persistenceBytes > 0) {
                parts = Fat32.writeTwoPartitionTable(io, opt.gpt, 0x0C, opt.label,
                        opt.persistenceLabel, opt.persistenceBytes / 512);
                layout = Fat32.formatAt(io, parts[0], parts[1], opt.label,
                        opt.clusterKb, null);
            } else {
                layout = Fat32.format(io, opt.gpt, opt.label,
                        opt.clusterKb, null);
            }
            Fat32.Writer writer = new Fat32.Writer(io, layout);
            for (Iso9660.Entry e : entries) {
                checkCancelled(prog);
                if (e.dir) {
                    writer.ensureDir(e.path);
                } else {
                    InputStream in = entryStream(src, e, opt);
                    try {
                        long size = entrySize(e, opt, in);
                        if (verifier != null) in = verifier.track(e.path, size, in);
                        writer.addFile(e.path, size, in,
                                prog, done, total);
                    } finally {
                        in.close();
                    }
                }
            }
            writer.finish();
            if (parts != null && !(io instanceof LayoutProbe)) writePersistence(io, parts[2], parts[3], opt, prog);
        }
    }

    /** Never holds a reference to the physical device. FSInfo reads are scratch only. */
    private static final class LayoutProbe implements BlockIO {
        private final int sector;
        private final long blocks;
        LayoutProbe(BlockIO device) { sector = device.blockSize(); blocks = device.totalBlocks(); }
        public long totalBlocks() { return blocks; }
        public int blockSize() { return sector; }
        public String displayName() { return "ISO preflight"; }
        public void close() {}
        public void sync() {}
        public void read(long lba, byte[] data, int offset, int count) {
            java.util.Arrays.fill(data, offset, offset + count, (byte) 0);
        }
        public void write(long lba, byte[] data, int offset, int count) throws IOException {
            if (count < 0 || count % sector != 0 || lba < 0 || lba > blocks - count / sector)
                throw new IOException("ISO allocation exceeds drive");
        }
    }


    // Boot configs edited in ISO mode so the persistence partition activates.
    private static boolean isBootConfig(String path) {
        String n = path.toLowerCase();
        int slash = n.lastIndexOf('/');
        if (slash >= 0) n = n.substring(slash + 1);
        return n.equals("grub.cfg") || n.equals("isolinux.cfg")
                || n.equals("syslinux.cfg") || n.equals("txt.cfg")
                || n.equals("loopback.cfg") || n.equals("live.cfg");
    }

    private static byte[] patchedConfig(Iso9660.Source src, Iso9660.Entry e,
                                        Options opt) throws Exception {
        if (opt.persistenceBytes <= 0 || !isBootConfig(e.path) || e.size > 4 * 1024 * 1024)
            return null;
        InputStream in = Iso9660.openEntry(src, e);
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int r;
        while ((r = in.read(buf)) >= 0) bos.write(buf, 0, r);
        in.close();
        String param = opt.persistenceConf ? "persistence" : "persistent";
        String text = new String(bos.toByteArray(), "UTF-8");
        if (text.contains(param)) return null;
        String[] lines = text.split("\n", -1);
        boolean changed = false;
        for (int i = 0; i < lines.length; i++) {
            String t = lines[i].trim().toLowerCase();
            if (t.startsWith("linux ") || t.startsWith("linuxefi ")
                    || t.startsWith("kernel ") || t.startsWith("append ")) {
                lines[i] = lines[i].replaceAll("\\s+$", "") + " " + param;
                changed = true;
            }
        }
        if (!changed) return null;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < lines.length; i++) {
            if (i > 0) sb.append("\n");
            sb.append(lines[i]);
        }
        return sb.toString().getBytes("UTF-8");
    }

    private static final class Patched extends java.io.ByteArrayInputStream {
        Patched(byte[] data) { super(data); }
    }

    private static InputStream entryStream(Iso9660.Source src, Iso9660.Entry e,
                                           Options opt) throws Exception {
        if (e instanceof WimSplit.Part) return ((WimSplit.Part) e).open(src);
        byte[] patched = patchedConfig(src, e, opt);
        return patched == null ? Iso9660.openEntry(src, e) : new Patched(patched);
    }

    private static long entrySize(Iso9660.Entry e, Options opt, InputStream in) {
        return in instanceof Patched ? ((Patched) in).available() : e.size;
    }

    private static void writePersistence(BlockIO io, long startSector,
            long sectors, Options opt, Progress prog) throws Exception {
        String lbl = opt.persistenceLabel == null || opt.persistenceLabel.isEmpty()
                ? "casper-rw" : opt.persistenceLabel;
        Ext2Image ext2 = new Ext2Image(sectors * 512L, lbl, opt.persistenceConf);
        byte[] buf = new byte[256 * 1024];
        long done = 0, lba = startSector;
        int r;
        while ((r = ext2.read(buf)) >= 0) {
            int padded = r % 512 == 0 ? r : r + 512 - r % 512;
            for (int i = r; i < padded; i++) buf[i] = 0;
            io.write(lba, buf, 0, padded);
            lba += padded / 512;
            done += r;
            if (prog != null) {
                if (prog.isCancelled()) { ext2.close(); throw new IOException("cancelled"); }
                prog.onProgress("write", done, ext2.size());
            }
        }
        ext2.close();
        io.sync();
    }

    public static void format(BlockIO io, Options opt, Progress prog) throws Exception {
        checkedCapacity(io);
        if (io.totalBlocks() < Fat32.PART_START + 65536 + 34)
            throw new IOException("drive too small");
        checkCancelled(prog);
        if ("NTFS".equalsIgnoreCase(opt.fs)) {
            NtfsSetup.format(io, opt, prog);
            return;
        }
        if (!opt.quickFormat) zeroWholeDrive(io, prog);
        if ("exFAT".equalsIgnoreCase(opt.fs)) {
            ExFat.format(io, opt.gpt, opt.label, opt.clusterKb, prog);
        } else {
            Fat32.format(io, opt.gpt, opt.label, opt.clusterKb, prog);
        }
    }

    static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder();
        for (byte v : b) sb.append(String.format("%02x", v));
        return sb.toString();
    }
}
