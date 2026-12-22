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
        private int address(long lba) {
            // Map the last 33 sectors to the unused end of the memory fixture.
            if (lba >= totalBlocks()-33) return bytes.length-(int)(totalBlocks()-lba)*sector;
            if (lba < 0 || lba*sector >= bytes.length-33*sector) throw new AssertionError("unmapped sector");
            return (int)lba*sector;
        }
        public void write(long lba, byte[] data, int off, int len) {
            System.arraycopy(data, off, bytes, address(lba), len);
        }
        public void read(long lba, byte[] data, int off, int len) {
            System.arraycopy(bytes, address(lba), data, off, len);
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

    private static void damagedMetadata(String expected) throws Exception {
        Disk disk = new Disk(512);
        boolean gpt = expected.startsWith("GPT");
        Fat32.Layout layout = Fat32.format(disk, gpt, "TEST", 0, null);
        new Fat32.Writer(disk, layout).finish();
        int firstFat = (int)(layout.partStart + layout.reserved) * 512;
        int secondFat = firstFat + (int)layout.fatSize * 512;
        if (expected.equals("MBR partition")) disk.bytes[454] ^= 1;
        if (expected.equals("GPT header checksum")) disk.bytes[512+56] ^= 1;
        if (expected.equals("GPT entries checksum")) disk.bytes[1024+32] ^= 1;
        if (expected.equals("GPT backup checksum")) disk.bytes[disk.bytes.length-512+56] ^= 1;
        if (expected.equals("GPT backup entries")) disk.bytes[disk.bytes.length-33*512+32] ^= 1;
        if (expected.equals("FAT mirror")) disk.bytes[secondFat+8] ^= 1;
        if (expected.equals("directory chain")) {
            Arrays.fill(disk.bytes, firstFat+8, firstFat+12, (byte)0);
            Arrays.fill(disk.bytes, secondFat+8, secondFat+12, (byte)0);
        }
        try {
            new IsoVerifier().verify(disk, false, null);
            throw new AssertionError("accepted corrupt " + expected);
        } catch (IOException e) {
            if (!e.getMessage().contains(expected)) throw e;
        }
    }

    public static void main(String[] args) throws Exception {
        for (boolean corrupt : new boolean[]{false, true}) {
            run(false, 512, corrupt);
            run(false, 4096, corrupt);
            run(true, 512, corrupt);
        }
        for (String issue : new String[]{"MBR partition", "GPT header checksum",
                "GPT entries checksum", "GPT backup checksum", "GPT backup entries", "FAT mirror", "directory chain"})
            damagedMetadata(issue);
        System.out.println("ISO readback: 13 cases passed");
    }
}
