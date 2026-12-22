package com.ali.flasher;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.util.Arrays;
import java.util.Random;

/** Exercises ISO parsing, flash planning, extraction and readback without a real USB device. */
public final class IsoRoundTripTest {
    private static final int SECTOR = 2048;
    private static final byte[] EXPECTED = new byte[SECTOR + 37];
    static { new Random(739).nextBytes(EXPECTED); }

    private static int record(byte[] iso, int pos, int extent, int size, int flags, String name) {
        int len = (34 + name.length()) & ~1;
        iso[pos] = (byte)len;
        for (int i = 0; i < 4; i++) {
            iso[pos+2+i] = iso[pos+9-i] = (byte)(extent >>> (8*i));
            iso[pos+10+i] = iso[pos+17-i] = (byte)(size >>> (8*i));
        }
        iso[pos+25] = (byte)flags;
        iso[pos+28] = iso[pos+31] = 1;
        iso[pos+32] = (byte)name.length();
        for (int i = 0; i < name.length(); i++) iso[pos+33+i] = (byte)name.charAt(i);
        return pos + len;
    }

    private static Iso9660.Source image() {
        final byte[] iso = new byte[26 * SECTOR];
        for (int p = 16*SECTOR; p <= 17*SECTOR; p += SECTOR) {
            iso[p] = (byte)(p == 16*SECTOR ? 1 : 255);
            System.arraycopy(new byte[]{'C','D','0','0','1',1}, 0, iso, p+1, 6);
        }
        record(iso, 16*SECTOR+156, 20, SECTOR, 2, "\0");
        int p = record(iso, 20*SECTOR, 20, SECTOR, 2, "\0");
        p = record(iso, p, 20, SECTOR, 2, "\1");
        p = record(iso, p, 21, SECTOR, 0x80, "A.TXT;1");
        record(iso, p, 24, 37, 0, "A.TXT;1");
        System.arraycopy(EXPECTED, 0, iso, 21*SECTOR, SECTOR);
        // An incorrect implementation that simply adds lengths would read this gap.
        Arrays.fill(iso, 22*SECTOR, 24*SECTOR, (byte)0x55);
        System.arraycopy(EXPECTED, SECTOR, iso, 24*SECTOR, 37);
        return new Iso9660.Source() {
            public InputStream open() { return new ByteArrayInputStream(iso); }
            public long size() { return iso.length; }
            public String name() { return "two-extents.iso"; }
        };
    }

    private static void roundTrip(boolean exfat) throws Exception {
        IsoVerifierTest.Disk disk = new IsoVerifierTest.Disk(512);
        FlashEngine.Options options = new FlashEngine.Options();
        options.mode = Detector.MODE_ISO;
        options.fs = exfat ? "exFAT" : "FAT32";
        options.verify = true;
        final boolean[] verified = {false};
        FlashEngine.flashIsoFiles(disk, image(), options, new Progress() {
            public boolean isCancelled() { return false; }
            public void onProgress(String phase, long done, long total) {
                if ("verify".equals(phase) && done == EXPECTED.length && done == total)
                    verified[0] = true;
            }
        });
        if (!verified[0]) throw new AssertionError("missing full verification");
        // Independently compare against the original bytes, not the ISO parser's output.
        IsoVerifier check = new IsoVerifier();
        try (InputStream in = check.track("A.TXT", EXPECTED.length, new ByteArrayInputStream(EXPECTED))) {
            byte[] buf = new byte[512];
            while (in.read(buf) >= 0) { /* hash expected payload */ }
        }
        check.verify(disk, exfat, null);
    }

    public static void main(String[] args) throws Exception {
        roundTrip(false);
        roundTrip(true);
        System.out.println("Multi-extent ISO roundtrip: FAT32 and exFAT passed");
    }
}
