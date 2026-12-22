package com.ali.flasher;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.Collections;
import java.util.Random;

/** Run from the repository root. An optional scratch directory keeps the sparse images. */
public final class NtfsVolumeTest {
    private static final long START = 2048;

    private static final class Disk implements BlockIO {
        final FileChannel channel;
        final long sectors;
        Disk(FileChannel channel, long sectors) {
            this.channel = channel;
            this.sectors = sectors;
        }
        public int blockSize() { return 512; }
        public long totalBlocks() { return START + sectors; }
        public void sync() throws IOException { channel.force(true); }
        public String displayName() { return "synthetic"; }
        public void close() { /* owned by enclosing try-with-resources */ }
        private void seek(long lba, int len) throws IOException {
            if (lba < START || len % 512 != 0 || lba > totalBlocks() - len / 512)
                throw new AssertionError("outside partition: " + lba);
            channel.position(lba * 512);
        }
        public void write(long lba, byte[] b, int off, int len) throws IOException {
            seek(lba, len);
            ByteBuffer buf = ByteBuffer.wrap(b, off, len);
            while (buf.hasRemaining()) channel.write(buf);
        }
        public void read(long lba, byte[] b, int off, int len) throws IOException {
            seek(lba, len);
            ByteBuffer buf = ByteBuffer.wrap(b, off, len);
            while (buf.hasRemaining()) if (channel.read(buf) <= 0) throw new IOException("short read");
        }
    }

    private static void exercise(Path dir, int mb, String extension, boolean keep) throws Exception {
        long sectors = mb * 2048L;
        byte[] source = new byte[2048 + 300013];
        new Random(17).nextBytes(source);
        Iso9660.Source image = new Iso9660.Source() {
            public InputStream open() { return new ByteArrayInputStream(source); }
            public long size() { return source.length; }
            public String name() { return "synthetic.iso"; }
        };
        Iso9660.Entry file = null;
        if (!extension.equals("empty")) {
            file = new Iso9660.Entry();
            file.extent = 1;
            file.size = source.length - 2048;
            file.path = "sources/install." + extension;
        }
        NtfsVolume volume = new NtfsVolume(name -> Files.newInputStream(Paths.get("assets", name)),
                START, sectors, file);
        Path path = dir.resolve(extension + "-" + mb + ".img");
        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.CREATE_NEW,
                StandardOpenOption.SPARSE, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            Disk disk = new Disk(channel, sectors);
            volume.write(disk, image, null, true);
            if (channel.size() != disk.totalBlocks() * 512 || !NtfsReader.isNtfs(disk, START))
                throw new AssertionError("unexpected volume size or signature");
            if (file != null) {
                MessageDigest digest = MessageDigest.getInstance("SHA-256");
                digest.update(source, 2048, source.length - 2048);
                byte[] hash = digest.digest();
                NtfsReader.verify(disk, START, Collections.singletonMap(file.path, hash), null);
                StringBuilder hex = new StringBuilder();
                for (byte value : hash) hex.append(String.format("%02x", value & 255));
                System.out.println(file.path + " SHA256 " + hex);
            }
        }
        if (!keep) Files.delete(path);
        System.out.println("PASS " + path);
    }

    /** Optional host-only 64-bit data test. Never allocate the entire payload in RAM. */
    private static void large(Path dir) throws Exception {
        final long length=(1L<<32)+65539;
        Iso9660.Source source=new Iso9660.Source() {
            public long size(){return length;}
            public String name(){return "install.wim";}
            public InputStream open(){
                return new InputStream() {
                    long pos;
                    public int read(){return pos>=length?-1:pos++<(1L<<32)?0:87;}
                    public int read(byte[] b,int off,int len){
                        if(pos>=length)return -1;
                        int size=(int)Math.min(len,(pos<(1L<<32)?(1L<<32):length)-pos);
                        java.util.Arrays.fill(b,off,off+size,(byte)(pos<(1L<<32)?0:87));
                        pos+=size;
                        return size;
                    }
                };
            }
        };
        Iso9660.Entry e=new Iso9660.Entry();
        e.path="sources/install.wim"; e.size=length;
        long sectors=5120L*2048;
        NtfsVolume volume=new NtfsVolume(name->Files.newInputStream(Paths.get("assets",name)),
                START,sectors,e);
        Path path=dir.resolve("over4g.img");
        try(FileChannel ch=FileChannel.open(path,StandardOpenOption.CREATE_NEW,
                StandardOpenOption.SPARSE,StandardOpenOption.READ,StandardOpenOption.WRITE)){
            volume.write(new Disk(ch,sectors),source,null,true);
        }
        System.out.println("PASS 4295032835-byte NTFS write and readback "+path);
    }

    public static void main(String[] args) throws Exception {
        boolean keep = args.length > 0;
        Path dir = keep ? Files.createTempDirectory(Paths.get(args[0]), "ntfs-")
                : Files.createTempDirectory("ntfs-");
        if(args.length>1 && "--large".equals(args[1])) large(dir);
        exercise(dir, 256, "wim", keep);
        exercise(dir, 5120, "esd", keep);
        exercise(dir, 256, "empty", keep);
        if (!keep) Files.delete(dir);
    }
}
