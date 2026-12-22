package test;

import com.ali.flasher.BlockIO;
import com.ali.flasher.FlashEngine;
import com.ali.flasher.Iso9660;
import com.ali.flasher.Progress;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.zip.GZIPOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Self-contained JVM regressions. No USB access or external fixture files. */
public final class FlashSafetyTest {
    private static final int CHUNK = 256 * 1024;

    private static final class Drive implements BlockIO {
        final int sector;
        final byte[] bytes;
        int writes;
        Drive(int sector, int capacity) {
            this.sector = sector;
            bytes = new byte[capacity];
            Arrays.fill(bytes, (byte) 0xa5);
        }
        public int blockSize() { return sector; }
        public long totalBlocks() { return bytes.length / sector; }
        public String displayName() { return "fixture"; }
        public void close() {}
        public void sync() {}
        public void write(long lba, byte[] b, int off, int len) {
            writes++;
            if (len % sector != 0) throw new AssertionError("unaligned write");
            System.arraycopy(b, off, bytes, Math.toIntExact(lba * sector), len);
        }
        public void read(long lba, byte[] b, int off, int len) {
            if (len % sector != 0) throw new AssertionError("unaligned read");
            System.arraycopy(bytes, Math.toIntExact(lba * sector), b, off, len);
        }
    }

    private static Iso9660.Source image(final byte[] b) {
        return new Iso9660.Source() {
            public InputStream open() { return new ByteArrayInputStream(b); }
            public long size() { return b.length; }
            public String name() { return "test.img"; }
        };
    }

    private static byte[] tar(byte[] payload) {
        byte[] data = new byte[1536 + (payload.length+511)/512*512];
        byte[] name = "boot.img".getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(name,0,data,0,name.length);
        byte[] length = String.format(java.util.Locale.ROOT,"%011o",payload.length).getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(length,0,data,124,length.length);
        Arrays.fill(data,148,156,(byte)32);
        data[156] = '0';
        System.arraycopy("ustar".getBytes(StandardCharsets.US_ASCII),0,data,257,5);
        int sum = 0;
        for(int i=0;i<512;i++) sum += data[i]&255;
        System.arraycopy(String.format(java.util.Locale.ROOT,"%06o",sum).getBytes(StandardCharsets.US_ASCII),0,data,148,6);
        data[154] = 0;
        System.arraycopy(payload,0,data,512,payload.length);
        return data;
    }

    private static byte[] gzip(byte[] b) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (GZIPOutputStream zip = new GZIPOutputStream(out)) { zip.write(b); }
        return out.toByteArray();
    }

    // Default DEFLATED entries have unknown length until their data descriptor.
    private static byte[] zip(byte[] payload, boolean corrupt) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int descriptor;
        try (ZipOutputStream zip = new ZipOutputStream(out)) {
            zip.putNextEntry(new ZipEntry("tiny.img"));
            zip.write(new byte[64]);
            zip.closeEntry();
            zip.putNextEntry(new ZipEntry("main.img"));
            zip.write(payload);
            zip.closeEntry();
            descriptor = out.size() - 16;
            zip.putNextEntry(new ZipEntry("last.img"));
            zip.write(new byte[128]);
            zip.closeEntry();
        }
        byte[] result = out.toByteArray();
        if (result[descriptor] != 'P' || result[descriptor + 1] != 'K'
                || result[descriptor + 2] != 7 || result[descriptor + 3] != 8)
            throw new AssertionError("expected ZIP data descriptor");
        if (corrupt) result[descriptor + 4] ^= 1;
        return result;
    }

    // One primary descriptor and a root directory with one small file.
    private static Iso9660.Source iso() throws IOException {
        byte[] data = new byte[20 * 2048];
        int pvd = 16 * 2048;
        data[pvd] = 1;
        System.arraycopy("CD001".getBytes(StandardCharsets.US_ASCII), 0, data, pvd + 1, 5);
        data[pvd + 6] = 1;
        int root = pvd + 156;
        data[root] = 34;
        data[root + 2] = 18;
        data[root + 11] = 8; // 2048 bytes
        data[root + 25] = 2;
        data[root + 32] = 1;
        int file = 18 * 2048;
        data[file] = 38;
        data[file + 2] = 19;
        data[file + 10] = 1;
        data[file + 32] = 5;
        System.arraycopy("A.TXT".getBytes(StandardCharsets.US_ASCII), 0, data, file + 33, 5);
        Iso9660.Source src = image(data);
        if (Iso9660.list(src).size() != 1) throw new AssertionError("bad ISO fixture");
        return src;
    }

    private interface Job { void run() throws Exception; }
    private static int failures;
    private static void reject(String name, Drive drive, Job job) throws Exception {
        try {
            job.run();
            failures++;
            System.err.println("FAIL accepted " + name);
        } catch (IOException expected) {
            if (drive.writes != 0) {
                failures++;
                System.err.println("FAIL " + name + " writes before rejection = " + drive.writes);
            } else {
                System.out.println("PASS rejected before writing: " + name);
            }
        }
    }

    public static void main(String[] args) throws Exception {
        FlashEngine.Options full = new FlashEngine.Options();
        full.quickFormat = false;
        byte[] big = new byte[CHUNK + 1];
        Iso9660.Source compressed = image(gzip(big));
        Drive raw = new Drive(512, CHUNK);
        reject("oversize RAW", raw, () -> FlashEngine.flashRaw(raw, image(big), full, null));
        Drive gz = new Drive(512, CHUNK);
        reject("oversize gzip", gz, () -> FlashEngine.flashRaw(gz, compressed, full, null));
        Drive quick = new Drive(512, CHUNK);
        reject("oversize gzip quick format", quick, () ->
                FlashEngine.flashRaw(quick, compressed, new FlashEngine.Options(), null));
        Drive empty = new Drive(512, CHUNK);
        reject("empty image", empty, () ->
                FlashEngine.flashRaw(empty, image(new byte[0]), full, null));
        Drive crc = new Drive(512, 2 * CHUNK);
        byte[] damaged = gzip(big);
        damaged[damaged.length - 8] ^= 1; // CRC32 in gzip trailer, after a full chunk
        reject("damaged gzip trailer", crc, () ->
                FlashEngine.flashRaw(crc, image(damaged), full, null));
        Drive cancelled = new Drive(512, 2 * CHUNK);
        Progress stop = new Progress() {
            public void onProgress(String phase, long done, long total) {}
            public boolean isCancelled() { return true; }
        };
        reject("cancelled RAW", cancelled, () ->
                FlashEngine.flashRaw(cancelled, image(big), full, stop));

        Drive incompatible = new Drive(4096, 65 * 1024 * 1024);
        FlashEngine.Options isoOptions = new FlashEngine.Options();
        isoOptions.quickFormat = false;
        isoOptions.fs = "exFAT";
        Iso9660.Source disc = iso();
        reject("exFAT on 4 KiB sectors", incompatible, () ->
                FlashEngine.flashIsoFiles(incompatible, disc, isoOptions, null));

        byte[] payload = new byte[CHUNK + 73];
        Arrays.fill(payload, (byte) 42);
        Drive resume = new Drive(512, CHUNK + 512);
        System.arraycopy(payload, 0, resume.bytes, 0, CHUNK);
        resume.bytes[CHUNK - 1] ^= 1;
        FlashEngine.Options options = new FlashEngine.Options();
        options.resumeFromBytes = CHUNK;
        options.verify = false; // resume safety must not depend on optional final verification
        reject("corrupt resume prefix", resume, () ->
                FlashEngine.flashRaw(resume, image(payload), options, null));
        resume.bytes[CHUNK - 1] = payload[CHUNK - 1];
        options.verify = true;
        FlashEngine.flashRaw(resume, image(payload), options, null);
        if (!Arrays.equals(resume.bytes, Arrays.copyOf(payload, CHUNK + 512)))
            throw new AssertionError("resume with valid prefix or tail padding failed");

        Drive exact = new Drive(4096, CHUNK);
        byte[] fit = Arrays.copyOf(payload, CHUNK);
        FlashEngine.flashRaw(exact, image(gzip(fit)), full, null);
        if (!Arrays.equals(exact.bytes, fit)) throw new AssertionError("exact-fit gzip failed");
        Drive badZip = new Drive(512, 2 * CHUNK);
        Iso9660.Source badArchive = image(zip(payload, true));
        reject("damaged ZIP descriptor", badZip, () ->
                FlashEngine.flashRaw(badZip, badArchive, full, null));
        Drive zipTarget = new Drive(512, 2 * CHUNK);
        FlashEngine.flashRaw(zipTarget, image(zip(payload, false)), full, null);
        if (!Arrays.equals(zipTarget.bytes, Arrays.copyOf(payload, 2 * CHUNK)))
            throw new AssertionError("ZIP did not extract the largest image");
        System.out.println("PASS ZIP data descriptor and largest image selection");
        // A framed LZ4 stream of 4096 identical bytes, including back-references.
        byte[] lz4 = {4, 34, 77, 24, 100, 112, -71, 33, 0, 0, 0, 31, 7, 1, 0, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -17, -64, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7, 0, 0, 0, 0, 9, 96, -77, 7};
        Drive lzTarget = new Drive(512,4096);
        FlashEngine.flashRaw(lzTarget,image(lz4),full,null);
        for (byte v : lzTarget.bytes) if (v != 7) throw new AssertionError("invalid LZ4 decode");
        System.out.println("PASS framed LZ4");
        Drive tarTarget = new Drive(512,2*CHUNK);
        FlashEngine.flashRaw(tarTarget,image(gzip(tar(payload))),full,null);
        if (!Arrays.equals(tarTarget.bytes,Arrays.copyOf(payload,2*CHUNK)))
            throw new AssertionError("wrote TAR envelope instead of its image");
        Drive emptyZip = new Drive(512,CHUNK);
        reject("empty ZIP",emptyZip,() -> FlashEngine.flashRaw(emptyZip,
                image(new byte[]{80,75,5,6,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0}),full,null));
        System.out.println("PASS gzip wrapped TAR image");
        if (failures > 0) throw new AssertionError(failures + " unsafe flash cases");
        System.out.println("PASS valid resume, tail padding and exact-fit gzip");
    }
}
