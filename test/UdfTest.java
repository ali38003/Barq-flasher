package com.ali.flasher;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.List;

/** Minimal optical layout and optional Microsoft IMAPI2 fixture readback. */
public final class UdfTest implements Iso9660.Source {
    private static final int B = 2048;
    private final byte[] data = new byte[320 * B];
    private final ByteBuffer b = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
    public InputStream open() { return new ByteArrayInputStream(data); }
    public long size() { return data.length; }
    public String name() { return "fixture.iso"; }

    private void tag(int sector, int type, int loc) {
        int p = sector * B;
        b.putShort(p, (short)type).putShort(p + 2, (short)2).putInt(p + 12, loc);
        int sum = 0;
        for (int i = 0; i < 16; i++) if (i != 4) sum += data[p + i] & 255;
        data[p + 4] = (byte)sum;
    }

    private void ref(int p, int block) {
        b.putInt(p, B).putInt(p + 4, block);
    }

    private UdfTest() throws IOException {
        b.position(16 * B + 1); b.put("BEA01".getBytes("US-ASCII"));
        b.position(17 * B + 1); b.put("NSR02".getBytes("US-ASCII"));
        tag(256, 2, 256);
        b.putInt(256 * B + 16, B * 3).putInt(256 * B + 20, 32);
        tag(32, 5, 32);
        b.putInt(32 * B + 188, 270).putInt(32 * B + 192, 50);
        tag(33, 6, 33);
        int v = 33 * B;
        b.putInt(v + 212, B).putInt(v + 264, 6).putInt(v + 268, 1);
        b.put(v + 440, (byte)1).put(v + 441, (byte)6);
        ref(v + 248, 0);
        tag(34, 8, 34);
        tag(270, 256, 0);
        ref(270 * B + 400, 1);
        tag(271, 261, 1);
        int d = 271 * B;
        b.putShort(d + 20, (short)4).put(d + 27, (byte)4);
        b.putLong(d + 56, 48).putInt(d + 172, 8).putInt(d + 176, 48).putInt(d + 180, 2);
        tag(272, 257, 2);
        int id = 272 * B;
        b.put(id + 19, (byte)9).put(id + 38, (byte)8);
        b.position(id + 39); b.put("boot.wim".getBytes("US-ASCII"));
        ref(id + 20, 3);
        tag(273, 266, 3);
        int f = 273 * B;
        b.putShort(f + 20, (short)4).put(f + 27, (byte)5).putShort(f + 34, (short)1);
        b.putLong(f + 56, B + 2).putInt(f + 212, 32);
        ref(f + 216, 4);
        b.putInt(f + 232, 2).putInt(f + 236, 8);
        data[275 * B - 1] = 11;
        data[278 * B] = 12;
        data[278 * B + 1] = 13;
    }

    private static void check(boolean ok) { if (!ok) throw new AssertionError(); }
    private void reject(String reason) throws Exception {
        try {
            Iso9660.list(this);
            throw new AssertionError("expected " + reason);
        } catch (IOException expected) {
            if (!expected.getMessage().contains(reason)) throw expected;
        }
    }

    private static void real(String path) throws Exception {
        final File file = new File(path);
        Iso9660.Source src = new Iso9660.Source() {
            public InputStream open() throws IOException { return new FileInputStream(file); }
            public long size() { return file.length(); }
            public String name() { return file.getName(); }
        };
        check(Iso9660.isIso(src));
        List<Iso9660.Entry> files = Iso9660.list(src);
        check(files.size() == 3);
        boolean wim = false, setup = false;
        for (Iso9660.Entry e : files) {
            if (e.dir) continue;
            try (DataInputStream in = new DataInputStream(Iso9660.openEntry(src, e))) {
                byte[] bytes = new byte[(int)e.size];
                in.readFully(bytes);
                check(in.read() == -1);
                if (e.path.equals("sources/install.wim"))
                    wim = Arrays.equals(bytes, "fake install data".getBytes("US-ASCII"));
                if (e.path.equals("setup.exe")) setup = Arrays.equals(bytes, new byte[5000]);
            }
        }
        check(wim && setup);
    }

    public static void main(String[] args) throws Exception {
        UdfTest t = new UdfTest();
        check(Iso9660.isIso(t));
        Iso9660.Entry file = Iso9660.list(t).get(0);
        check(file.path.equals("boot.wim") && file.size == B + 2);
        try (InputStream in = Iso9660.openAt(t, file, B - 1)) {
            check(in.read() == 11 && in.read() == 12 && in.read() == 13 && in.read() == -1);
        }
        int f = 273 * B;
        t.b.putInt(f + 236, 50);
        t.reject("outside partition");
        t.b.putInt(f + 236, 8).putInt(f + 232, 1);
        t.reject("incomplete allocation");
        t.b.putInt(f + 232, 0x40000002);
        t.reject("sparse");
        t.b.putShort(f + 34, (short)3).putLong(f + 56, 2).putInt(f + 212, 2);
        t.b.putShort(f + 216, (short)0x0807);
        try (InputStream in = Iso9660.openEntry(t, Iso9660.list(t).get(0))) {
            check(in.read() == 7 && in.read() == 8 && in.read() == -1);
        }
        t.b.put(272 * B + 18, (byte)2);
        t.ref(272 * B + 20, 1);
        t.reject("cycle");
        // A valid-looking empty ISO bridge must never mask corrupt UDF.
        t.b.position(16 * B + 1); t.b.put("CD001".getBytes("US-ASCII"));
        t.data[256 * B + 4]++;
        t.reject("descriptor tag");
        for (String path : args) real(path);
        System.out.println("PASS UDF extents, embedded data, invalid media, bridge, external images: " + args.length);
    }
}
