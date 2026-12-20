package test;

import com.ali.flasher.BlockIO;
import com.ali.flasher.NtfsReader;
import com.ali.flasher.Progress;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.Map;

public class NtfsReaderTest {
    private static class Disk implements BlockIO {
        byte[] b;
        Disk(byte[] bytes) { b = bytes; }
        public long totalBlocks() { return b.length / 512; }
        public int blockSize() { return 512; }
        public void read(long block, byte[] dst, int off, int n) {
            if (n % 512 != 0) throw new AssertionError("unaligned read");
            System.arraycopy(b, Math.toIntExact(block * 512), dst, off, n);
        }
        public void write(long block, byte[] src, int off, int n) { throw new AssertionError("write"); }
        public String displayName() { return "fixture"; }
        public void sync() {}
        public void close() {}
    }

    private static byte[] sha(byte[] b) throws Exception {
        return MessageDigest.getInstance("SHA-256").digest(b);
    }

    private static void put(byte[] b, int offset, int n, long value) {
        for (int i = 0; i < n; i++) b[offset + i] = (byte) (value >>> (i * 8));
    }

    private static int resident(byte[] b, int p, int kind, byte[] value) {
        int length = (24 + value.length + 7) & ~7;
        put(b, p, 4, kind);
        put(b, p + 4, 4, length);
        put(b, p + 16, 4, value.length);
        put(b, p + 20, 2, 24);
        System.arraycopy(value, 0, b, p + 24, value.length);
        return p + length;
    }

    private static final int BASE = 7;
    private static int lcn(int n) { return BASE * 512 + n * 1024; }

    private static void file(byte[] disk, int id, int parent, String name,
                             byte[] data, byte[] runs) throws Exception {
        byte[] b = new byte[1024];
        put(b, 0, 4, 0x454c4946);
        put(b, 4, 2, 48);
        put(b, 6, 2, 3);
        put(b, 16, 2, 1);
        put(b, 20, 2, 56);
        put(b, 22, 2, data == null ? 3 : 1);
        put(b, 28, 4, 1024);
        put(b, 44, 4, id);
        byte[] fn = new byte[66 + 2 * name.length()];
        put(fn, 0, 6, parent);
        fn[6] = 1;
        fn[64] = (byte) name.length();
        fn[65] = 1;
        System.arraycopy(name.getBytes("UTF-16LE"), 0, fn, 66, fn.length - 66);
        int p = resident(b, 56, 0x30, fn);
        if (runs != null) {
            put(b, p, 4, 0x80);
            put(b, p + 4, 4, 72);
            b[p + 8] = 1;
            put(b, p + 24, 8, (data.length - 1) / 1024);
            put(b, p + 32, 2, 64);
            put(b, p + 40, 8, (data.length + 1023) & ~1023);
            put(b, p + 48, 8, data.length);
            put(b, p + 56, 8, data.length);
            System.arraycopy(runs, 0, b, p + 64, runs.length);
            p += 72;
        } else if (data != null) p = resident(b, p, 0x80, data);
        put(b, p, 4, -1);
        put(b, 24, 4, p + 8);
        put(b, 48, 2, 0xcafe);
        for (int i = 1; i <= 2; i++) {
            System.arraycopy(b, 512 * i - 2, b, 48 + 2 * i, 2);
            put(b, 512 * i - 2, 2, 0xcafe);
        }
        System.arraycopy(b, 0, disk, lcn(id < 12 ? id + 4 : id + 9), 1024);
    }

    static void reject(Disk disk, Map<String, byte[]> expected, Progress progress) throws Exception {
        try {
            NtfsReader.verify(disk, BASE, expected, progress);
            throw new AssertionError("verification unexpectedly passed");
        } catch (IOException ok) { /* expected */ }
    }

    static void synthetic() throws Exception {
        byte[] b = new byte[lcn(64)];
        Disk disk = new Disk(b);
        int base = BASE * 512;
        System.arraycopy("NTFS    ".getBytes("US-ASCII"), 0, b, base + 3, 8);
        put(b, base + 11, 2, 512);
        b[base + 13] = 2;
        put(b, base + 40, 8, 127);
        put(b, base + 48, 8, 4);
        b[base + 64] = -10;
        put(b, base + 510, 2, 0xaa55);
        if (!NtfsReader.isNtfs(disk, BASE) || NtfsReader.isNtfs(disk, 0))
            throw new AssertionError("NTFS detection");
        file(b, 0, 5, "$MFT", new byte[28 * 1024], new byte[]{17, 12, 4, 17, 16, 17, 0});
        file(b, 5, 5, ".", null, null);
        file(b, 24, 5, "sources", null, null);
        byte[] small = new byte[436], big = new byte[1735];
        new java.util.Random(10).nextBytes(small);
        new java.util.Random(11).nextBytes(big);
        file(b, 25, 24, "test.bin", small, null);
        file(b, 26, 24, "sample.bin", big, new byte[]{17, 1, 55, 17, 1, -7, 0});
        System.arraycopy(big, 0, b, lcn(55), 1024);
        System.arraycopy(big, 1024, b, lcn(48), big.length - 1024);
        Map<String, byte[]> expected = new HashMap<String, byte[]>();
        expected.put("sources/test.bin", sha(small));
        expected.put("sources/sample.bin", sha(big));
        NtfsReader.verify(disk, BASE, expected, null);
        for (int index : new int[]{lcn(48) + 700, lcn(34) + 510, lcn(34) + 405,
                lcn(35) + 1022, lcn(4) + 510, base + 510}) {
            b[index] ^= 1;
            reject(disk, expected, null);
            b[index] ^= 1;
        }
        reject(disk, expected, new Progress() {
            public void onProgress(String phase, long done, long total) {}
            public boolean isCancelled() { return true; }
        });
        expected.put("sources/absent", sha(new byte[0]));
        reject(disk, expected, null);
        System.out.println("PASS fragmented MFT, signed runs, resident fixups, corruption, cancellation and missing files");
    }
    public static void main(String[] args) throws Exception {
        synthetic();
        // Optional independent 64 MiB volume generated by DiscUtils.Ntfs.
        if (args.length > 0) {
            Disk raw = new Disk(Files.readAllBytes(Paths.get(args[0])));
            Map<String, byte[]> expected = new HashMap<String, byte[]>();
            for (int n : new int[] {0, 55, 300031})
                expected.put("sources/file" + n + ".bin", sha(new byte[n]));
            NtfsReader.verify(raw, 0, expected, null);
            System.out.println("PASS independent NTFS fixture");
        }
    }
}
