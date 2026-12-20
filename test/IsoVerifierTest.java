package com.ali.flasher;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.Random;

/** Runs only against a memory disk. */
public class IsoVerifierTest {
    static final class Disk implements BlockIO {
        final byte[] bytes = new byte[16 * 1024 * 1024];
        final int sector;
        Disk(int sector) { this.sector = sector; }
        public int blockSize() { return sector; }
        public long totalBlocks() { return 320L * 1024 * 1024 / sector; }
        public void write(long lba, byte[] data, int off, int len) {
            // The GPT backup sits outside the test data region.
            if (lba * sector < bytes.length)
                System.arraycopy(data, off, bytes, (int)lba * sector, len);
        }
        public void read(long lba, byte[] data, int off, int len) {
            System.arraycopy(bytes, (int)lba * sector, data, off, len);
        }
        public void sync() {}
        public String displayName() { return "memory"; }
        public void close() {}
    }

    private static void run(boolean exfat, int sector, boolean corrupt) throws Exception {
        Disk disk = new Disk(sector);
        IsoVerifier verifier = new IsoVerifier();
        Fat32.Writer fat = null;
        ExFatWriter ex = null;
        if (exfat) {
            long blocks = Fat32.writePartitionTable(disk, false, 7, "TEST");
            ex = new ExFatWriter(disk, Fat32.PART_START, blocks, "TEST");
        } else {
            fat = new Fat32.Writer(disk, Fat32.format(disk, true, "TEST", 0, null));
        }
        byte[] data = new byte[130037];
        new Random(77).nextBytes(data);
        String dir = "EFI/BOOT";
        String target = "BOOTX64.EFI";
        int start = -1;
        for (int i = 0; i < 24; i++) {
            String name = i == 0 ? target : "extended name for test " + i + ".txt";
            byte[] content = i == 0 ? data : new byte[i-1];
            String path = dir + "/" + name;
            try (InputStream in = verifier.track(path, content.length, new ByteArrayInputStream(content))) {
                if (exfat) ex.addFile(dir, name, content.length, in, null, null, 0);
                else fat.addFile(path, content.length, in, null, null, 0);
            }
        }
        if (exfat) ex.finish();
        else fat.finish();
        if (corrupt) {
            for (int p = 0; p < disk.bytes.length; p += sector) {
                if (disk.bytes[p] == data[0] && Arrays.equals(Arrays.copyOfRange(disk.bytes, p, p+32),
                        Arrays.copyOf(data, 32))) {
                    start = p;
                    break;
                }
            }
            if (start == -1) throw new AssertionError("test payload missing");
            disk.bytes[start + data.length - 1] ^= 1;
        }
        try {
            verifier.verify(disk, exfat, null);
            if (corrupt) throw new AssertionError("corruption accepted");
        } catch (IOException e) {
            if (!corrupt || !e.getMessage().contains(dir + "/" + target + " SHA-256")) throw e;
        }
    }

    public static void main(String[] args) throws Exception {
        for (boolean corrupt : new boolean[]{false, true}) {
            run(false, 512, corrupt);
            run(false, 4096, corrupt);
            run(true, 512, corrupt);
        }
        System.out.println("ISO readback: 6 cases passed");
    }
}
