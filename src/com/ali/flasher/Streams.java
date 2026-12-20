package com.ali.flasher;

import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream;
import org.apache.commons.compress.compressors.lz4.FramedLZ4CompressorInputStream;
import org.tukaani.xz.XZInputStream;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/** Transparent decompression for image files: gz, xz, bz2, lz4, zip, tar(+compressed). */
public class Streams {
    public static class Opened {
        public InputStream in;
        public long innerSize = -1;   // uncompressed size if known
        public String innerName;
        public String compression;    // null if plain
    }

    public static String sniffCompression(byte[] head) {
        if (head.length >= 2 && (head[0] & 0xFF) == 0x1F && (head[1] & 0xFF) == 0x8B) return "gz";
        if (head.length >= 6 && (head[0] & 0xFF) == 0xFD && head[1] == '7' && head[2] == 'z'
                && head[3] == 'X' && head[4] == 'Z') return "xz";
        if (head.length >= 3 && head[0] == 'B' && head[1] == 'Z' && head[2] == 'h') return "bz2";
        if (head.length >= 4 && head[0] == 'P' && head[1] == 'K' && head[2] == 3 && head[3] == 4) return "zip";
        if (head.length >= 6 && head[0] == '7' && head[1] == 'z' && (head[2] & 0xFF) == 0xBC) return "7z";
        if (head.length >= 4 && (head[0] & 0xFF) == 0x28 && (head[1] & 0xFF) == 0xB5
                && (head[2] & 0xFF) == 0x2F && (head[3] & 0xFF) == 0xFD) return "zst";
        if (head.length >= 4 && (head[0] & 0xFF) == 0x04 && (head[1] & 0xFF) == 0x22
                && (head[2] & 0xFF) == 0x4D && (head[3] & 0xFF) == 0x18) return "lz4";
        if (head.length >= 265 && head[257] == 'u' && head[258] == 's' && head[259] == 't') return "tar";
        return null;
    }

    /** Open the (possibly compressed) image as a plain byte stream. */
    public static Opened openImage(Iso9660.Source src) throws IOException {
        byte[] head = Iso9660.readAt(src, 0, 512);
        String comp = head == null ? null : sniffCompression(head);
        Opened o = new Opened();
        o.compression = comp;
        if (comp == null) {
            o.in = new BufferedInputStream(src.open(), 256 * 1024);
            o.innerSize = src.size();
            o.innerName = src.name();
            return o;
        }
        if (comp.equals("7z") || comp.equals("zst")) {
            throw new IOException("unsupported-compression:" + comp);
        }
        InputStream raw = new BufferedInputStream(src.open(), 256 * 1024);
        InputStream in = raw;
        if (comp.equals("gz")) in = new GZIPInputStream(raw, 256 * 1024);
        else if (comp.equals("xz")) in = new XZInputStream(raw);
        else if (comp.equals("bz2")) in = new BZip2CompressorInputStream(raw);
        else if (comp.equals("lz4")) in = new FramedLZ4CompressorInputStream(raw);
        else if (comp.equals("zip")) {
            // Two passes: first find largest entry, then reopen and seek to it.
            raw.close();
            String best = null;
            long bestSize = -1;
            int index = 0, chosen = -1;
            try (ZipInputStream z = new ZipInputStream(new BufferedInputStream(src.open()))) {
                ZipEntry e;
                while ((e = z.getNextEntry()) != null) {
                    // Streaming ZIPs store the size and CRC after the data.
                    z.closeEntry();
                    if (!e.isDirectory() && e.getSize() > bestSize) {
                        bestSize = e.getSize();
                        best = e.getName();
                        chosen = index;
                    }
                    index++;
                }
            }
            if (chosen < 0) throw new IOException("empty zip");
            ZipInputStream z2 = new ZipInputStream(new BufferedInputStream(src.open(), 256 * 1024));
            try {
                for (int i = 0; i <= chosen; i++) {
                    ZipEntry e = z2.getNextEntry();
                    if (e == null || (i == chosen && !best.equals(e.getName())))
                        throw new IOException("zip changed");
                }
                o.in = z2; o.innerSize = bestSize; o.innerName = best;
                return o;
            } catch (IOException error) {
                z2.close();
                throw error;
            }
        } else if (comp.equals("tar")) {
            raw.close();
            String best = null; long bestSize = -1;
            TarArchiveInputStream t = new TarArchiveInputStream(new BufferedInputStream(src.open()));
            TarArchiveEntry e;
            while ((e = t.getNextTarEntry()) != null) {
                if (!e.isDirectory() && e.getSize() > bestSize) {
                    bestSize = e.getSize(); best = e.getName();
                }
            }
            t.close();
            if (best == null) throw new IOException("empty tar");
            TarArchiveInputStream t2 = new TarArchiveInputStream(
                    new BufferedInputStream(src.open(), 256 * 1024));
            while ((e = t2.getNextTarEntry()) != null) {
                if (e.getName().equals(best)) break;
            }
            o.in = t2; o.innerSize = bestSize; o.innerName = best;
            return o;
        }
        // Compressed single stream: peek inner magic is handled by detector separately.
        o.in = new BufferedInputStream(in, 256 * 1024);
        o.innerName = stripExt(src.name());
        return o;
    }

    public static String stripExt(String name) {
        if (name == null) return null;
        String[] exts = {".gz", ".xz", ".bz2", ".lz4", ".zip", ".tar", ".tgz"};
        String lower = name.toLowerCase();
        for (String e : exts)
            if (lower.endsWith(e)) return name.substring(0, name.length() - e.length());
        return name;
    }
}
