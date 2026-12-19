package test;

import com.ali.flasher.*;

import java.io.*;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;

public class Test {
    static class FileBlockIO implements BlockIO {
        final RandomAccessFile raf;
        final long blocks;
        FileBlockIO(String path, long sizeBytes) throws IOException {
            raf = new RandomAccessFile(path, "rw");
            raf.setLength(sizeBytes);
            blocks = sizeBytes / 512;
        }
        public int blockSize() { return 512; }
        public long totalBlocks() { return blocks; }
        public synchronized void write(long lba, byte[] buf, int off, int len) throws IOException {
            raf.seek(lba * 512);
            raf.write(buf, off, len);
        }
        public synchronized void read(long lba, byte[] buf, int off, int len) throws IOException {
            raf.seek(lba * 512);
            raf.readFully(buf, off, len);
        }
        public void sync() throws IOException { raf.getFD().sync(); }
        public String displayName() { return "file"; }
        public void close() { try { raf.close(); } catch (Exception e) {} }
    }

    static Iso9660.Source fileSource(final File f) {
        return new Iso9660.Source() {
            public InputStream open() throws IOException { return new FileInputStream(f); }
            public long size() { return f.length(); }
            public String name() { return f.getName(); }
        };
    }

    static Progress prog = new Progress() {
        public void onProgress(String phase, long done, long total) {}
        public boolean isCancelled() { return false; }
    };

    static void check(boolean cond, String msg) {
        System.out.println((cond ? "PASS " : "FAIL ") + msg);
        if (!cond) System.exit(1);
    }

    public static void main(String[] args) throws Exception {
        String dir = args[0];
        // 1) FAT32 format + writer
        FileBlockIO io = new FileBlockIO(dir + "/fat32.img", 2L * 1024 * 1024 * 1024);
        Fat32.Layout l = Fat32.format(io, false, "ALI FLASH", prog);
        Fat32.Writer w = new Fat32.Writer(io, l);
        byte[] efi = new byte[300000];
        new Random(1).nextBytes(efi);
        byte[] esd = new byte[5 * 1024 * 1024];
        new Random(2).nextBytes(esd);
        long[] done = new long[1];
        w.addFile("EFI/BOOT/BOOTX64.EFI", efi.length, new ByteArrayInputStream(efi), prog, done, 0);
        w.addFile("sources/install.esd", esd.length, new ByteArrayInputStream(esd), prog, done, 0);
        w.addFile("setup.exe", 12345, new ByteArrayInputStream(new byte[12345]), prog, done, 0);
        w.addFile("a very long file name with spaces.txt", 5,
                new ByteArrayInputStream("hello".getBytes("UTF-8")), prog, done, 0);
        w.finish();
        io.close();
        Files.write(Paths.get(dir + "/efi.sha"), sha(efi).getBytes());
        Files.write(Paths.get(dir + "/esd.sha"), sha(esd).getBytes());
        System.out.println("fat32 written");

        // 2) exFAT format
        io = new FileBlockIO(dir + "/exfat.img", 8L * 1024 * 1024 * 1024);
        ExFat.format(io, false, "ALI FLASH", prog);
        io.close();
        System.out.println("exfat written");

        // 3) GPT + FAT32
        io = new FileBlockIO(dir + "/gpt.img", 4L * 1024 * 1024 * 1024);
        Fat32.format(io, true, "ALI FLASH", prog);
        io.close();
        System.out.println("gpt written");

        // 4) Detector + windows flash from ISO made by python (win.iso), linux iso
        File winIso = new File(dir + "/win.iso");
        if (winIso.exists()) {
            Detector.Result r = Detector.detect(fileSource(winIso));
            System.out.println("win detect: kind=" + r.kind + " mode=" + r.mode + " os=" + r.osLabelEn);
            check("windows-iso".equals(r.kind) && "windows".equals(r.mode), "windows detection");
            io = new FileBlockIO(dir + "/winusb.img", 2L * 1024 * 1024 * 1024);
            FlashEngine.Options o = new FlashEngine.Options();
            o.mode = "windows"; o.verify = true;
            FlashEngine.flashWindows(io, fileSource(winIso), o, prog);
            io.close();
            System.out.println("windows usb written");
        }
        File linIso = new File(dir + "/linux.iso");
        if (linIso.exists()) {
            Detector.Result r = Detector.detect(fileSource(linIso));
            System.out.println("linux detect: kind=" + r.kind + " mode=" + r.mode);
            check("raw".equals(r.mode), "linux raw mode");
        }

        // 5) Raw flash of compressed images (gz/xz/bz2/zip made by python) + verify
        for (String ext : new String[]{"gz", "xz", "bz2", "zip"}) {
            File f = new File(dir + "/img.bin." + ext);
            if (!f.exists()) continue;
            Detector.Result r = Detector.detect(fileSource(f));
            System.out.println(ext + " detect: comp=" + r.compression + " kind=" + r.kind);
            io = new FileBlockIO(dir + "/raw-" + ext + ".img", 256L * 1024 * 1024);
            FlashEngine.Options o = new FlashEngine.Options();
            o.verify = true;
            FlashEngine.flashRaw(io, fileSource(f), o, prog);
            io.close();
            System.out.println("raw " + ext + " written+verified");
        }

        // 6) DMG trailer detection
        File dmg = new File(dir + "/mac.dmg");
        if (dmg.exists()) {
            Detector.Result r = Detector.detect(fileSource(dmg));
            System.out.println("dmg detect: kind=" + r.kind + " unsupported=" + r.unsupported);
            check(r.unsupported, "dmg honest limit");
        }
        System.out.println("ALL JAVA TESTS DONE");
    }

    static String sha(byte[] b) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        StringBuilder sb = new StringBuilder();
        for (byte v : md.digest(b)) sb.append(String.format("%02x", v));
        return sb.toString();
    }
}
