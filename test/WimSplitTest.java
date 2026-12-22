package com.ali.flasher;

import java.io.*;
import java.nio.*;
import java.util.*;

/** Synthetic resources, including a range crossing 4 GiB without allocating it. */
public final class WimSplitTest {
    static final class Image implements Iso9660.Source {
        final byte[] prefix = new byte[512];
        final ByteBuffer b = ByteBuffer.wrap(prefix).order(ByteOrder.LITTLE_ENDIAN);
        final long size;

        Image(long fileSize) {
            b.putLong(0, 0x0000004d4957534dL).putInt(8,208).putInt(12,0x10d00);
            b.putShort(40,(short)1).putShort(42,(short)1).putInt(44,1);
            descriptor(48,208,150,2);
            descriptor(72,358,4,2);
            b.putInt(358,1234);
            descriptor(208,362,10,2);
            descriptor(258,372,fileSize,0);
            descriptor(308,372+fileSize,fileSize,0);
            size = 372 + fileSize * 2;
        }
        void descriptor(int pos, long start, long len, long flags) {
            b.putLong(pos,len | flags << 56).putLong(pos+8,start).putLong(pos+16,len);
            if (pos >= 208) b.putShort(pos+24,(short)1);
        }
        public String name() { return "sources/install.wim"; }
        public long size() { return size; }
        public InputStream open() {
            return new InputStream() {
                long pos;
                public int read() {
                    if (pos >= size) return -1;
                    if (pos < prefix.length) return prefix[(int)pos++] & 255;
                    return (int)(pos++ & 255);
                }
                public long skip(long n) { long step = Math.min(size-pos,n); pos+=step; return step; }
            };
        }
        Iso9660.Entry entry() {
            Iso9660.Entry e = new Iso9660.Entry();
            e.path = name(); e.size = size; return e;
        }
    }
    static void check(boolean ok) { if (!ok) throw new AssertionError(); }
    public static void main(String[] args) throws Exception {
        Image image = new Image(110);
        List<WimSplit.Part> parts = WimSplit.split(image,image.entry(),450);
        check(parts.size() == 2);
        byte[] guid = null;
        for (int i = 0; i < 2; i++) {
            WimSplit.Part p = parts.get(i);
            byte[] data = new byte[(int)p.size];
            try (DataInputStream in = new DataInputStream(p.open(image))) {
                in.readFully(data);
                check(in.read() == -1);
            }
            ByteBuffer b = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
            check(b.getShort(40) == i+1 && b.getShort(42) == 2 && (b.getInt(16)&8) != 0);
            byte[] id = Arrays.copyOfRange(data,24,40);
            if (guid != null) check(Arrays.equals(guid,id));
            guid = id;
            int table = (int)b.getLong(56);
            check(b.getLong(table+8) == 208 && b.getShort(table+24) == i+1);
            check(b.getInt((int)b.getLong(80)) == 1234);
            check(Arrays.equals(Arrays.copyOfRange(data,208,table),
                    Arrays.copyOfRange(materialize(image),i==0?362:482,i==0?482:592)));
        }
        Image large = new Image(3L << 30);
        List<Iso9660.Entry> set = WimSplit.prepare(large,Collections.singletonList(large.entry()));
        check(set.size()==2 && set.get(1).path.equals("sources/install2.swm"));
        for (Iso9660.Entry part : set) check(part.size < (1L<<32) && part.size > (3L<<30));
        large.b.put(265,(byte)16);
        try {
            WimSplit.prepare(large,Collections.singletonList(large.entry()));
            throw new AssertionError("solid archive accepted");
        } catch (IOException expected) { check(expected.getMessage().contains("solid")); }
        Image malformed = new Image(110);
        malformed.b.putLong(258 + 16, 111);
        reject(malformed, "uncompressed resource length");
        malformed = new Image(110);
        malformed.b.putLong(258 + 8, 357);
        reject(malformed, "resource overlaps");
        malformed = new Image(110);
        malformed.b.putLong(72 + 8, 357);
        reject(malformed, "overlapping XML");
        System.out.println("PASS split WIM headers, resources, 6 GiB plan, solid and malformed rejection");
    }
    private static void reject(Image image, String reason) throws IOException {
        try {
            WimSplit.split(image, image.entry(), 450);
            throw new AssertionError("expected rejection: " + reason);
        } catch (IOException expected) {
            check(expected.getMessage().contains(reason));
        }
    }
    static byte[] materialize(Image image) throws IOException {
        byte[] bytes = new byte[(int)image.size()];
        try (DataInputStream in = new DataInputStream(image.open())) { in.readFully(bytes); }
        return bytes;
    }
}
