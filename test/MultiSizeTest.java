package test;

import com.ali.flasher.*;
import java.io.*;
import java.util.Arrays;
import java.util.Collections;
import java.util.zip.GZIPOutputStream;
import org.tukaani.xz.LZMA2Options;
import org.tukaani.xz.XZOutputStream;

public class MultiSizeTest {
    private static final int MB = 1024 * 1024;

    // Keep only the first 8 MiB of the fake disk. No external boot assets required.
    static class Disk implements BlockIO {
        final byte[] bytes = new byte[8 * MB];
        final byte[] lastSector = new byte[512];
        int writes;
        boolean large;
        public int blockSize() { return 512; }
        public long totalBlocks() { return (large ? 546 : 8) * 2048L; }
        public void write(long lba, byte[] b, int off, int len) {
            writes++;
            if (lba == totalBlocks() - 1) System.arraycopy(b, off, lastSector, 0, 512);
            if (lba * 512 < bytes.length) System.arraycopy(b, off, bytes, (int) lba * 512, len);
        }
        public void read(long lba, byte[] b, int off, int len) {
            System.arraycopy(bytes, (int) lba * 512, b, off, len);
        }
        public String displayName() { return "test"; }
        public void sync() {}
        public void close() {}
    }

    private static MultiEngine.Item item(byte[] payload, String name) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (GZIPOutputStream stream = new GZIPOutputStream(out)) { stream.write(payload); }
        final byte[] packed = out.toByteArray();
        MultiEngine.Item it = new MultiEngine.Item();
        it.fileName = name;
        it.fileSize = packed.length;
        it.src = new Iso9660.Source() {
            public InputStream open() { return new ByteArrayInputStream(packed); }
            public long size() { return packed.length; }
            public String name() { return name; }
        };
        return it;
    }

    interface Action { void run() throws Exception; }

    static void reject(Disk d, Action job) throws Exception {
        d.writes = 0;
        try {
            job.run();
            throw new AssertionError("unsafe job accepted");
        } catch (IOException expected) {
            if (d.writes != 0) throw new AssertionError("wrote before rejecting job", expected);
        }
    }

    public static void main(String[] args) throws Exception {
        Disk d = new Disk();
        d.large = true;
        byte[] payload = new byte[MB + 37];
        Arrays.fill(payload, (byte) 42);
        MultiEngine.Item compressed = item(payload, "linux.iso.gz");
        MultiEngine.Options options = new MultiEngine.Options();
        options.quickFormat = false;
        options.target = "BIOS";
        MultiEngine.BootAssets assets = new MultiEngine.BootAssets();
        assets.bootImg = new byte[512];
        ByteArrayOutputStream xz = new ByteArrayOutputStream();
        try (XZOutputStream core = new XZOutputStream(xz, new LZMA2Options(0))) {
            core.write(new byte[512]);
        }
        assets.coreImgXz = new ByteArrayInputStream(xz.toByteArray());
        // Data partition = 513 MiB, reserve = 33 MiB. Compressed fits, decoded exceeds.
        compressed.persistenceBytes = 479L * MB;
        reject(d, () -> MultiEngine.flashMulti(d, Collections.singletonList(compressed),
                assets, options, null));
        compressed.persistenceBytes = 0;
        Progress cancel = new Progress() {
            boolean stop;
            public void onProgress(String phase, long done, long total) { stop = true; }
            public boolean isCancelled() { return stop; }
        };
        reject(d, () -> MultiEngine.flashMulti(d, Collections.singletonList(compressed),
                assets, options, cancel));
        options.quickFormat = true;
        MultiEngine.flashMulti(d, Collections.singletonList(compressed), assets, options, null);
        if (!Arrays.equals(payload, ExFatEditor.open(d, 2048).readSmall("", "linux.iso")))
            throw new AssertionError("truncated compressed image in new layout");
        byte[] config = ("{\"theme\":{\"file\":\"/custom/theme.txt\"},\"persistence\":["
                + "{\"image\":\"/LINUX.ISO\",\"backend\":\"/persistence/linux.dat\"}]}")
                .getBytes("UTF-8");
        ExFatEditor preconfigured = ExFatEditor.open(d, 2048);
        preconfigured.ensureDir("ventoy");
        preconfigured.addBytes("ventoy", "ventoy.json", config);
        preconfigured.commit();
        compressed.persistenceBytes = 32L * MB;
        reject(d, () -> VentoyAdd.addSystems(d, Collections.singletonList(compressed), null));
        compressed.persistenceBytes = 0;

        Disk add = new Disk();
        long sectors = add.totalBlocks() - 2048;
        add.bytes[450] = 7;
        add.bytes[455] = 8;
        add.bytes[459] = (byte) (sectors >> 8);
        add.bytes[510] = 0x55;
        add.bytes[511] = (byte) 0xaa;
        ExFatWriter writer = new ExFatWriter(add, 2048, sectors, "Ventoy");
        writer.addBytes("", "LINUX.ISO", new byte[] {1, 2, 3});
        writer.ensureDir("ventoy");
        writer.addBytes("ventoy", "ventoy.json", config);
        writer.finish();
        if (!VentoyAdd.probe(add).isVentoy) throw new AssertionError("fixture");
        reject(add, () -> VentoyAdd.deleteSystem(add, "LINUX.ISO", null));
        MultiEngine.Item large = item(new byte[8 * MB], "large.img.gz");
        reject(add, () -> VentoyAdd.addSystems(add, Arrays.asList(compressed, large), null));
        VentoyAdd.addSystems(add, Collections.singletonList(compressed), null);
        ExFatEditor ed = ExFatEditor.open(add, 2048);
        if (!Arrays.equals(config, ed.readSmall("ventoy", "ventoy.json")))
            throw new AssertionError("ordinary addition rewrote unrelated Ventoy settings");
        if (!Arrays.equals(new byte[] {1, 2, 3}, ed.readSmall("", "LINUX.ISO"))
                || !Arrays.equals(payload, ed.readSmall("", "linux-2.iso")))
            throw new AssertionError("renaming or decoded length failed when adding to exFAT");
        options.scheme = "GPT";
        assets.ventoyDiskImgXz = new ByteArrayInputStream(xz.toByteArray());
        MultiEngine.flashMulti(d, Collections.singletonList(compressed), assets, options, null);
        byte[] guid = Arrays.copyOfRange(d.bytes, 512 + 56, 512 + 72);
        if (Arrays.equals(guid, new byte[16]) ||
                !Arrays.equals(guid, Arrays.copyOfRange(d.lastSector, 56, 72)))
            throw new AssertionError("inconsistent GPT disk GUIDs");
        System.out.println("PASS multi-boot and in-place add: decoded capacity, cancellation, contents, names, settings and GPT GUID");
    }
}
