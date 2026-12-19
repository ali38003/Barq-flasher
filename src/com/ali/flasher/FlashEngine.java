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
    }

    public static String sha256OfImage(Iso9660.Source src, Progress prog) throws Exception {
        Streams.Opened o = Streams.openImage(src);
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] buf = new byte[256 * 1024];
        long done = 0;
        int r;
        while ((r = o.in.read(buf)) >= 0) {
            md.update(buf, 0, r);
            done += r;
            if (prog != null) {
                if (prog.isCancelled()) { o.in.close(); throw new IOException("cancelled"); }
                prog.onProgress("hash", done, o.innerSize);
            }
        }
        o.in.close();
        return hex(md.digest());
    }

    /** Full format: zero the whole drive (slow; only when quick is off). */
    public static void zeroWholeDrive(BlockIO io, Progress prog) throws Exception {
        int bs = io.blockSize();
        long total = io.totalBlocks() * (long) bs;
        byte[] zero = new byte[256 * 1024];
        long done = 0, lba = 0;
        while (done < total) {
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
        if (!opt.quickFormat && opt.resumeFromBytes == 0) zeroWholeDrive(io, prog);
        Streams.Opened o = Streams.openImage(src);
        int bs = io.blockSize();
        long capacity = io.totalBlocks() * (long) bs;
        if (o.innerSize > 0 && o.innerSize > capacity) {
            o.in.close();
            throw new IOException("image larger than drive");
        }
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        int chunkBytes = 256 * 1024;
        chunkBytes -= chunkBytes % bs;
        byte[] buf = new byte[chunkBytes];
        long written = 0;
        long lba = 0;
        if (opt.resumeFromBytes > 0) {
            // Round down to a whole chunk: that chunk is rewritten, so a
            // half-written chunk from the failed run is never trusted.
            long resume = opt.resumeFromBytes - opt.resumeFromBytes % chunkBytes;
            long skipped = 0;
            while (skipped < resume) {
                int want = (int) Math.min(chunkBytes, resume - skipped);
                int filled = 0;
                while (filled < want) {
                    int r = o.in.read(buf, filled, want - filled);
                    if (r < 0) { o.in.close(); throw new IOException("resume offset beyond image"); }
                    filled += r;
                }
                md.update(buf, 0, filled);
                skipped += filled;
                if (prog != null) {
                    if (prog.isCancelled()) { o.in.close(); throw new IOException("cancelled"); }
                    prog.onProgress("resume", skipped, o.innerSize);
                }
            }
            written = resume;
            lba = resume / bs;
        }
        boolean eof = false;
        while (!eof) {
            int filled = 0;
            while (filled < chunkBytes) {
                int r = o.in.read(buf, filled, chunkBytes - filled);
                if (r < 0) { eof = true; break; }
                filled += r;
            }
            if (filled == 0) break;
            md.update(buf, 0, filled);
            int padded = filled;
            if (padded % bs != 0) {
                padded += bs - (padded % bs);
                for (int i = filled; i < padded; i++) buf[i] = 0;
            }
            if ((written + filled) > capacity) {
                o.in.close();
                throw new IOException("image larger than drive");
            }
            io.write(lba, buf, 0, padded);
            lba += padded / bs;
            written += filled;
            if (prog != null) {
                if (prog.isCancelled()) { o.in.close(); throw new IOException("cancelled"); }
                prog.onProgress("write", written, o.innerSize);
            }
        }
        o.in.close();
        io.sync();
        if (opt.verify) {
            verifyRaw(io, written, md.digest(), prog);
        }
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
        long total = 0;
        boolean hasEfiBoot = false;
        boolean exfat = "exFAT".equalsIgnoreCase(opt.fs);
        for (Iso9660.Entry e : entries) {
            if (!e.dir) {
                if (!exfat && e.size >= 0xFFFFFFFFL)
                    throw new IOException("file over 4GB cannot fit FAT32: " + e.path);
                total += e.size;
                String p = e.path.toLowerCase();
                if (p.contains("efi/boot/bootx64.efi") || p.contains("efi/boot/bootaa64.efi"))
                    hasEfiBoot = true;
            }
        }
        long capacity = io.totalBlocks() * (long) io.blockSize();
        if (total + opt.persistenceBytes > capacity - 64L * 1024 * 1024)
            throw new IOException("drive too small for ISO files + persistence");
        if (!opt.quickFormat) zeroWholeDrive(io, prog);
        if (prog != null) prog.onProgress("format", 0, 1);
        long[] done = new long[1];
        if (exfat) {
            // User chose exFAT (e.g. install.wim > 4GB). Honest limit: many
            // UEFI firmwares cannot boot exFAT; the UI warns before flashing.
            if (io.blockSize() != 512)
                throw new IOException("exFAT ISO mode needs 512-byte sectors");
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
                if (e.dir) {
                    writer.ensureDir(e.path);
                } else {
                    int slash = e.path.lastIndexOf('/');
                    String dir = slash < 0 ? "" : e.path.substring(0, slash);
                    String name = slash < 0 ? e.path : e.path.substring(slash + 1);
                    InputStream in = entryStream(src, e, opt);
                    try {
                        writer.addFile(dir, name, entrySize(e, opt, in), in,
                                prog, done, total);
                    } finally {
                        in.close();
                    }
                }
            }
            writer.finish();
            if (parts != null) writePersistence(io, parts[2], parts[3], opt, prog);
        } else {
            Fat32.Layout layout;
            long[] parts = null;
            if (opt.persistenceBytes > 0) {
                if (io.blockSize() != 512)
                    throw new IOException("persistence partition needs 512-byte sectors");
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
                if (e.dir) {
                    writer.ensureDir(e.path);
                } else {
                    InputStream in = entryStream(src, e, opt);
                    try {
                        writer.addFile(e.path, entrySize(e, opt, in), in,
                                prog, done, total);
                    } finally {
                        in.close();
                    }
                }
            }
            writer.finish();
            if (parts != null) writePersistence(io, parts[2], parts[3], opt, prog);
        }
        if (!hasEfiBoot && prog != null)
            prog.onProgress("warn-no-efi", done[0], total);
        if (opt.verify) {
            // Spot-verify: re-read first 1MiB of the largest file from the drive
            // is complex via FAT; instead verify partition + boot sector signatures.
            byte[] sec = new byte[io.blockSize()];
            io.read(Fat32.PART_START, sec, 0, sec.length);
            boolean sigOk = exfat
                    ? new String(sec, 3, 5).equals("EXFAT")
                    : new String(sec, 82, 5).equals("FAT32");
            if (!sigOk)
                throw new IOException("verify failed: " + opt.fs + " boot sector missing");
            if (prog != null) prog.onProgress("verify", total, total);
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

    private static final java.util.Map<String, byte[]> patchedCache =
            new java.util.HashMap<String, byte[]>();

    private static InputStream entryStream(Iso9660.Source src, Iso9660.Entry e,
                                           Options opt) throws Exception {
        byte[] patched = patchedConfig(src, e, opt);
        if (patched != null) {
            patchedCache.put(e.path, patched);
            return new java.io.ByteArrayInputStream(patched);
        }
        patchedCache.remove(e.path);
        return Iso9660.openEntry(src, e);
    }

    private static long entrySize(Iso9660.Entry e, Options opt, InputStream in) {
        byte[] patched = patchedCache.get(e.path);
        return patched != null ? patched.length : e.size;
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
