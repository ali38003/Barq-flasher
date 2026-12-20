package com.ali.flasher;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.security.MessageDigest;
import java.util.Collections;
import java.util.Random;

/** Exercise both Windows partition layouts on private scratch files, never a raw device. */
public final class NtfsSetupTest {
    private static final int SECTOR = 2048;
    private static final byte[] EFI = payload(3109);
    private static final byte[] BOOT = payload(9021);
    private static final byte[] INSTALL = payload(300013);

    private static byte[] payload(int size) {
        byte[] b = new byte[size];
        new Random(size).nextBytes(b);
        return b;
    }

    private static int entry(byte[] iso, int p, String name, int extent, byte[] file) {
        int size = file == null ? SECTOR : file.length;
        int length = (34 + name.length()) & ~1;
        iso[p] = (byte) length;
        for (int i = 0; i < 4; i++) {
            iso[p + 2 + i] = iso[p + 9 - i] = (byte) (extent >>> (8 * i));
            iso[p + 10 + i] = iso[p + 17 - i] = (byte) (size >>> (8 * i));
        }
        iso[p + 25] = (byte) (file == null ? 2 : 0);
        iso[p + 28] = iso[p + 31] = 1;
        iso[p + 32] = (byte) name.length();
        for (int i = 0; i < name.length(); i++) iso[p + 33 + i] = (byte) name.charAt(i);
        if (file != null) System.arraycopy(file, 0, iso, extent * SECTOR, size);
        return p + length;
    }

    private static Iso9660.Source image(boolean efi, boolean boot, boolean install) {
        byte[] iso = new byte[180 * SECTOR];
        for (int pos = 16 * SECTOR; pos <= 17 * SECTOR; pos += SECTOR) {
            iso[pos] = (byte) (pos == 16 * SECTOR ? 1 : 255);
            System.arraycopy(new byte[]{'C','D','0','0','1',1}, 0, iso, pos + 1, 6);
        }
        entry(iso, 16 * SECTOR + 156, "\0", 20, null);
        int p = entry(iso, 20 * SECTOR, "efi", 21, null);
        entry(iso, p, "sources", 23, null);
        entry(iso, 21 * SECTOR, "boot", 22, null);
        if (efi) entry(iso, 22 * SECTOR, "bootx64.efi;1", 24, EFI);
        p = 23 * SECTOR;
        if (boot) p = entry(iso, p, "boot.wim;1", 26, BOOT);
        if (install) entry(iso, p, "install.wim;1", 32, INSTALL);
        return new Iso9660.Source() {
            public String name() { return "setup.iso"; }
            public long size() { return iso.length; }
            public InputStream open() { return new ByteArrayInputStream(iso); }
        };
    }

    private static final class Disk implements BlockIO {
        private final RandomAccessFile file;
        long blocks = 512 * 2048L;
        int writes;
        Disk(RandomAccessFile file) { this.file = file; }
        public long totalBlocks() { return blocks; }
        public int blockSize() { return 512; }
        public void sync() throws IOException { file.getFD().sync(); }
        public String displayName() { return "scratch"; }
        public void close() { /* owner closes the file */ }
        private void seek(long block, int length) throws IOException {
            if (block < 0 || length % 512 != 0 || block > blocks - length / 512)
                throw new AssertionError("out of bounds I/O");
            file.seek(block * 512);
        }
        public void read(long block, byte[] b, int off, int len) throws IOException {
            seek(block, len);
            file.readFully(b, off, len);
        }
        public void write(long block, byte[] b, int off, int len) throws IOException {
            writes++;
            seek(block, len);
            file.write(b, off, len);
        }
    }

    private static void reject(Disk disk, FlashEngine.Options opt, Iso9660.Source src) throws Exception {
        try {
            FlashEngine.flashWindows(disk, src, opt, null);
            throw new AssertionError("unsafe flash accepted");
        } catch (IOException expected) {
            if (disk.writes != 0) throw new AssertionError("write before rejection", expected);
        }
    }

    private static void expected(IsoVerifier v, String path, byte[] bytes) throws IOException {
        try (InputStream in = v.track(path, bytes.length, new ByteArrayInputStream(bytes))) {
            byte[] buf = new byte[4096];
            while (in.read(buf) >= 0) { /* digest original bytes independently of ISO parsing */ }
        }
    }

    static void run(File dir, NtfsVolume.Assets assets, boolean gpt, boolean keep) throws Exception {
        File scratch = File.createTempFile(gpt ? "gpt-" : "mbr-", ".img", dir);
        try (RandomAccessFile file = new RandomAccessFile(scratch, "rw")) {
            Disk disk = new Disk(file);
            FlashEngine.Options opt = new FlashEngine.Options();
            opt.mode = Detector.MODE_WINDOWS;
            opt.fs = "NTFS";
            opt.assets = assets;
            opt.gpt = gpt;
            opt.scheme = gpt ? "GPT" : "MBR";
            opt.target = "UEFI";
            opt.verify = true;
            opt.quickFormat = false;
            reject(disk, opt, image(false, true, true));
            reject(disk, opt, image(true, false, true));
            reject(disk, opt, image(true, true, false));
            disk.blocks = 320 * 2048L;
            reject(disk, opt, image(true, true, true));
            disk.blocks = 512 * 2048L;
            opt.quickFormat = true;
            FlashEngine.flashWindows(disk, image(true, true, true), opt, null);
            byte[] table = new byte[512];
            disk.read(gpt ? 2 : 0, table, 0, table.length);
            ByteBuffer b = ByteBuffer.wrap(table).order(ByteOrder.LITTLE_ENDIAN);
            long first = gpt ? b.getLong(32) : b.getInt(454);
            long last = gpt ? b.getLong(40) : first + b.getInt(458) - 1;
            long second = gpt ? b.getLong(160) : b.getInt(470);
            long end = gpt ? b.getLong(168) : second + b.getInt(474) - 1;
            if (first != 2048 || second != last + 1 || second != 257L * 2048
                    || end != disk.blocks - (gpt ? 34 : 1)
                    || (!gpt && (table[450] != 12 || table[466] != 7)))
                throw new AssertionError("invalid partition map");
            IsoVerifier verifier = new IsoVerifier();
            expected(verifier, "efi/boot/bootx64.efi", EFI);
            expected(verifier, "sources/boot.wim", BOOT);
            verifier.verify(disk, false, null);
            NtfsReader.verify(disk, second, Collections.singletonMap("sources/install.wim",
                    MessageDigest.getInstance("SHA-256").digest(INSTALL)), null);
            System.out.println("PASS " + opt.scheme + " FAT32 + NTFS and zero-write rejection " + scratch);
        } finally {
            if (!keep && !scratch.delete()) throw new IOException("cannot remove scratch file");
        }
    }

    public static void main(String[] args) throws Exception {
        File dir = args.length > 0 ? new File(args[0]) : null;
        File root = new File(args.length > 1 ? args[1] : "assets");
        NtfsVolume.Assets assets = name -> new FileInputStream(new File(root, name));
        run(dir, assets, false, dir != null);
        run(dir, assets, true, dir != null);
    }
}
