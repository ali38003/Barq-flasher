package com.ali.flasher;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

/** Read-only verification of regular files created on a fresh NTFS volume.
 * Traverses FILE records and unnamed data streams, not directory indexes.
 * Unsupported encodings or invalid metadata fail closed.
 */
public final class NtfsReader {
    private final BlockIO io;
    private final long start;
    private final int sector, record, cluster;
    private final long blocks;
    private final Progress progress;
    private final byte[] buffer = new byte[128 * 1024];
    private final Map<Long, Name> dirs = new HashMap<Long, Name>();

    private static void require(boolean ok, String detail) throws IOException {
        if (!ok) throw new IOException("NTFS verification failed: " + detail);
    }

    private static long num(byte[] b, int p, int n) {
        long value = 0;
        while (n > 0) value = (value << 8) | (b[p + --n] & 255L);
        return value;
    }

    private static int u16(byte[] b, int p) { return (int) num(b, p, 2); }

    private static boolean signature(byte[] boot) {
        return "NTFS    ".equals(new String(boot, 3, 8, StandardCharsets.US_ASCII))
                && u16(boot, 510) == 0xaa55;
    }

    public static boolean isNtfs(BlockIO io, long start) throws IOException {
        if (start < 0 || start >= io.totalBlocks() ||
                (io.blockSize() != 512 && io.blockSize() != 4096)) return false;
        byte[] b = new byte[io.blockSize()];
        io.read(start, b, 0, b.length);
        return signature(b) && u16(b, 11) == b.length;
    }

    private final Stream mft;

    private NtfsReader(BlockIO io, long start, Progress progress) throws IOException {
        this.io = io;
        this.start = start;
        this.progress = progress;
        sector = io.blockSize();
        require(start >= 0 && start < io.totalBlocks() && (sector == 512 || sector == 4096),
                "invalid geometry");
        byte[] boot = new byte[sector];
        io.read(start, boot, 0, sector);
        require(signature(boot) && u16(boot, 11) == sector, "boot sector");
        blocks = num(boot, 40, 8);
        require(blocks > 0 && blocks <= io.totalBlocks() - start && blocks <= Long.MAX_VALUE / sector,
                "volume length");
        int spc = boot[13] & 255;
        require(spc > 0 && spc <= 128 && Integer.bitCount(spc) == 1, "cluster size");
        cluster = sector * spc;
        int code = boot[64];
        require(code >= -16, "record size");
        record = code < 0 ? 1 << -code : code * cluster;
        require(record >= sector && record <= 65536 && Integer.bitCount(record) == 1, "record size");
        long first = num(boot, 48, 8);
        require(first > 0 && first <= (blocks - record / sector) / spc, "MFT address");
        byte[] b = new byte[record];
        io.read(start + first * spc, b, 0, record);
        require(unseal(b), "missing MFT");
        mft = data(b);
        require(mft.literal == null && mft.runs.get(0).block == first * spc
                && mft.size >= 6L * record && mft.size % record == 0
                && mft.size / record <= 1000000, "MFT mapping");
    }

    // Restore update sequence replacements only after checking each sector trailer.
    private boolean unseal(byte[] b) throws IOException {
        if (num(b, 0, 4) == 0 && u16(b, 22) == 0) return false;
        require(num(b, 0, 4) == 0x454c4946L, "FILE signature");
        if ((u16(b, 22) & 1) == 0) return false;
        int usa = u16(b, 4), count = u16(b, 6) - 1;
        require((count == record / 512 || count == record / sector)
                && usa >= 40 && usa + 2 * (count + 1) <= u16(b, 20)
                && u16(b, 20) < record, "update sequence bounds");
        for (int i = 1; i <= count; i++) {
            int end = i * (record / count) - 2;
            require(u16(b, end) == u16(b, usa), "torn FILE record");
            b[end] = b[usa + i * 2];
            b[end + 1] = b[usa + i * 2 + 1];
        }
        return true;
    }

    private static int attribute(byte[] b, int type) throws IOException {
        int end = (int) num(b, 24, 4);
        int p = u16(b, 20);
        require(end <= b.length && end >= p + 4, "record bounds");
        while (p <= end - 4) {
            int kind = (int) num(b, p, 4);
            if (kind == -1) return -1;
            require(end - p >= 24, "attribute header");
            int len = (int) num(b, p + 4, 4);
            require(len >= 24 && len <= end - p && (len & 7) == 0, "attribute length");
            if (kind == type && b[p + 9] == 0) {
                if (type != 0x30) return p;
                int name = literal(b, p);
                require(num(b, p + 16, 4) >= 66, "short file name");
                if (b[name + 65] != 2) return p; // skip DOS aliases
            }
            p += len;
        }
        throw new IOException("NTFS attribute list missing terminator");
    }

    private static int literal(byte[] b, int p) throws IOException {
        int off = u16(b, p + 20);
        require(b[p + 8] == 0 && off >= 24 &&
                off + num(b, p + 16, 4) <= num(b, p + 4, 4), "resident attribute");
        return p + off;
    }

    private static final class Name {
        long parent;
        String text;
        int sequence, parentSequence;
    }

    private static Name name(byte[] b) throws IOException {
        int p = attribute(b, 0x30);
        require(p >= 0, "missing FILE_NAME");
        int off = literal(b, p);
        int length = 2 * (b[off + 64] & 255);
        require(length > 0 && 66 + length <= num(b, p + 16, 4), "file name bounds");
        Name n = new Name();
        n.parent = num(b, off, 6);
        n.parentSequence = u16(b, off + 6);
        n.sequence = u16(b, 16);
        n.text = new String(b, off + 66, length, StandardCharsets.UTF_16LE);
        require(n.text.indexOf('/') < 0 && n.text.indexOf('\\') < 0, "file name");
        return n;
    }

    private String path(Name n) throws IOException {
        String out = n.text;
        for (int depth = 0; depth < 256; depth++) {
            Name parent = dirs.get(n.parent);
            require(parent != null && (n.parentSequence == 0 || n.parentSequence == parent.sequence),
                    "missing or stale parent " + n.parent + " for " + n.text);
            if (n.parent == 5) return out;
            out = parent.text + "/" + out;
            n = parent;
        }
        throw new IOException("NTFS directory cycle or excessive depth");
    }

    private static final class Run {
        long block, length;
        Run(long block, long length) { this.block = block; this.length = length; }
    }

    private static final class Stream {
        byte[] literal;
        long size;
        final ArrayList<Run> runs = new ArrayList<Run>();
    }

    private Stream data(byte[] b) throws IOException {
        int p = attribute(b, 0x80);
        require(p >= 0 && u16(b, p + 12) == 0, "missing or unsupported data stream");
        Stream s = new Stream();
        if (b[p + 8] == 0) {
            int off = literal(b, p);
            s.size = num(b, p + 16, 4);
            s.literal = Arrays.copyOfRange(b, off, off + (int) s.size);
            return s;
        }
        int end = p + (int) num(b, p + 4, 4);
        require(b[p + 8] == 1 && end - p >= 64 && num(b, p + 16, 8) == 0, "data header");
        int cursor = p + u16(b, p + 32);
        s.size = num(b, p + 48, 8);
        require(cursor >= p + 64 && s.size > 0 && s.size <= blocks * sector
                && num(b, p + 56, 8) == s.size, "uninitialized or invalid stream");
        long lcn = 0, span = 0, limit = blocks / (cluster / sector);
        while (cursor < end && b[cursor] != 0) {
            int header = b[cursor++] & 255;
            int n = header & 15, d = header >> 4;
            require(n > 0 && n <= 8 && d > 0 && d <= 8 && end - cursor >= n + d, "run encoding");
            long length = num(b, cursor, n);
            cursor += n;
            int shift = (8 - d) * 8;
            long delta = (num(b, cursor, d) << shift) >> shift;
            cursor += d;
            require(delta >= -lcn && delta <= limit - lcn, "run offset");
            lcn += delta;
            require(length > 0 && length <= limit - lcn && length <= limit - span, "run extent");
            span += length;
            s.runs.add(new Run(lcn * (cluster / sector), length * (cluster / sector)));
        }
        require(cursor < end && span * cluster >= s.size && span - 1 == num(b, p + 24, 8),
                "incomplete run list");
        return s;
    }

    private void cancel() throws IOException {
        if (progress != null && progress.isCancelled()) throw new IOException("cancelled");
    }

    // All requests are sector aligned. A request can span several non-adjacent runs.
    private void read(Stream s, long offset, byte[] dst, int bytes) throws IOException {
        long skip = offset / sector;
        int pos = 0;
        for (Run run : s.runs) {
            if (skip >= run.length) { skip -= run.length; continue; }
            int n = (int) Math.min((run.length - skip) * sector, bytes - pos);
            cancel();
            io.read(start + run.block + skip, dst, pos, n);
            pos += n;
            if (pos == bytes) return;
            skip = 0;
        }
        throw new IOException("short NTFS mapping");
    }

    private byte[] digest(Stream s) throws IOException {
        MessageDigest md;
        try { md = MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException e) { throw new AssertionError(e); }
        if (s.literal != null) return md.digest(s.literal);
        for (long offset = 0; offset < s.size;) {
            int n = (int) Math.min(buffer.length, s.size - offset);
            read(s, offset, buffer, (n + sector - 1) / sector * sector);
            md.update(buffer, 0, n);
            offset += n;
        }
        return md.digest();
    }

    private void scan(Map<String, byte[]> expected) throws IOException {
        Map<String, byte[]> remaining = new HashMap<String, byte[]>();
        for (Map.Entry<String, byte[]> e : expected.entrySet()) {
            String path = e.getKey().replace('\\', '/');
            while (path.startsWith("/")) path = path.substring(1);
            require(!path.isEmpty() && e.getValue() != null && e.getValue().length == 32
                    && remaining.put(path, e.getValue()) == null, "invalid expected file");
        }
        int pending = remaining.size();
        byte[] page = new byte[128 * 1024], b = new byte[record];
        for (int pass = 0; pass < 2; pass++) {
            for (long offset = 0; offset < mft.size;) {
                int bytes = (int) Math.min(page.length, mft.size - offset);
                read(mft, offset, page, bytes);
                for (int p = 0; p < bytes; p += record) {
                    long id = (offset + p) / record;
                    if (id < 16 && id != 5 && id != 11) continue;
                    System.arraycopy(page, p, b, 0, record);
                    if (!unseal(b) || num(b, 32, 8) != 0) continue;
                    boolean directory = (u16(b, 22) & 2) != 0;
                    if (pass == 0 && directory) dirs.put(id, name(b));
                    if (pass == 1 && !directory) {
                        String path = path(name(b));
                        if (!remaining.containsKey(path)) continue;
                        byte[] hash = remaining.put(path, null);
                        require(hash != null && MessageDigest.isEqual(hash, digest(data(b))), path);
                        pending--;
                    }
                }
                offset += bytes;
                if (progress != null) progress.onProgress("verify", pass * mft.size + offset, 2 * mft.size);
            }
            require(dirs.containsKey(5L), "root directory");
        }
        if (pending != 0) {
            for (Map.Entry<String, byte[]> e : remaining.entrySet())
                if (e.getValue() != null) throw new IOException("NTFS missing file: " + e.getKey());
        }
    }

    public static void verify(BlockIO io, long partitionStart, Map<String, byte[]> expectedHashes,
                              Progress prog) throws IOException {
        if (prog != null && prog.isCancelled()) throw new IOException("cancelled");
        new NtfsReader(io, partitionStart, prog).scan(expectedHashes);
    }
}
