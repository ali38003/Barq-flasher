package com.ali.flasher;

import java.io.IOException;
import java.io.InputStream;
import java.util.UUID;

/**
 * Generates a valid ext2 filesystem image as a stream (Ventoy persistence
 * backend). 4 KiB blocks, sparse superblock backups, root dir with
 * lost+found and optional persistence.conf ("/ union" for Debian-family).
 * Label is what the distro looks for: casper-rw (Ubuntu) or persistence.
 */
public class Ext2Image extends InputStream {
    private static final int BS = 4096;
    private static final int BPG = 32768;          // blocks per group
    private static final int IPG = 8192;           // inodes per group
    private static final int INODE_SIZE = 256;
    private static final int ITABLE_BLOCKS = IPG * INODE_SIZE / BS; // 512

    private final long totalBlocks;
    private final int groups;
    private final String label;
    private final boolean withConf;
    private final long[] groupDataStart;  // first data block per group
    private final int[] groupMeta;        // metadata blocks per group
    private final long rootDirBlock, lostFoundBlock, confBlock;
    private final long freeBlocks, freeInodes;
    private final byte[] uuid = new byte[16];

    private long pos = 0;
    private byte[] curBlock;
    private long curBlockIdx = -1;
    private int curOff = 0;

    public Ext2Image(long sizeBytes, String label, boolean withConf) {
        totalBlocks = Math.max(8192, sizeBytes / BS);
        groups = (int) ((totalBlocks + BPG - 1) / BPG);
        this.label = label;
        this.withConf = withConf;
        groupDataStart = new long[groups];
        groupMeta = new int[groups];
        long used = 0;
        for (int g = 0; g < groups; g++) {
            int meta = 2 + ITABLE_BLOCKS + (hasBackup(g) ? gdtBlocks() + 1 : 0);
            // block bitmap + inode bitmap + inode table (+ sb/gdt if backup)
            groupMeta[g] = meta;
            groupDataStart[g] = (long) g * BPG + meta;
            long groupBlocks = Math.min(BPG, totalBlocks - (long) g * BPG);
            used += Math.min(meta, groupBlocks);
        }
        rootDirBlock = groupDataStart[0];
        lostFoundBlock = rootDirBlock + 1;
        confBlock = withConf ? rootDirBlock + 2 : -1;
        used += withConf ? 3 : 2;
        freeBlocks = totalBlocks - used;
        freeInodes = (long) groups * IPG - (withConf ? 12 : 11);
        byte[] u = UUID.randomUUID().toString().replace("-", "").getBytes();
        for (int i = 0; i < 16; i++) uuid[i] = u[i % u.length];
    }

    public long size() { return totalBlocks * BS; }

    private int gdtBlocks() {
        return (int) Math.max(1, (groups * 32L + BS - 1) / BS);
    }

    private boolean hasBackup(int g) {
        if (g == 0 || g == 1) return true;
        int[] powers = {3, 5, 7};
        for (int p : powers) {
            long v = p;
            while (v < g) v *= p;
            if (v == g) return true;
        }
        return false;
    }

    @Override public int read() throws IOException {
        byte[] one = new byte[1];
        int n = read(one, 0, 1);
        return n < 0 ? -1 : one[0] & 0xFF;
    }

    @Override public int read(byte[] b, int off, int len) throws IOException {
        if (pos >= size()) return -1;
        int done = 0;
        while (done < len && pos < size()) {
            long blk = pos / BS;
            if (blk != curBlockIdx) {
                curBlock = makeBlock(blk);
                curBlockIdx = blk;
                curOff = (int) (pos % BS);
            }
            int n = Math.min(len - done, BS - curOff);
            System.arraycopy(curBlock, curOff, b, off + done, n);
            done += n; pos += n; curOff += n;
        }
        return done;
    }

    private byte[] makeBlock(long blk) {
        byte[] b = new byte[BS];
        int g = (int) (blk / BPG);
        long inGroup = blk % BPG;
        if (g >= groups) return b;
        int meta = groupMeta[g];
        if (hasBackup(g)) {
            if (inGroup == 0) { fillSuperblock(b, g); return b; }
            if (inGroup >= 1 && inGroup < 1 + gdtBlocks()) {
                fillGdt(b, (int) (inGroup - 1));
                return b;
            }
        }
        long bmpOff = hasBackup(g) ? 1 + gdtBlocks() : 0;
        if (inGroup == bmpOff) { fillBlockBitmap(b, g); return b; }
        if (inGroup == bmpOff + 1) { fillInodeBitmap(b, g); return b; }
        if (inGroup >= bmpOff + 2 && inGroup < bmpOff + 2 + ITABLE_BLOCKS) {
            if (g == 0) fillInodeTable(b, (int) (inGroup - bmpOff - 2));
            return b;
        }
        if (blk == rootDirBlock) { fillRootDir(b); return b; }
        if (blk == lostFoundBlock) { fillDotDir(b, 11, 2); return b; }
        if (blk == confBlock) {
            byte[] conf = "/ union\n".getBytes();
            System.arraycopy(conf, 0, b, 0, conf.length);
            return b;
        }
        return b;
    }

    private void fillSuperblock(byte[] blk, int group) {
        int o = 1024; // superblock starts 1024 bytes into block 0 of group
        // For backup groups the whole block is the superblock copy at offset 0?
        // ext2: backup superblock occupies the first block of the group, with
        // the struct at its start. Primary is at byte 1024 of the fs.
        if (group != 0) o = 0;
        long now = System.currentTimeMillis() / 1000;
        p32(blk, o + 0, (long) groups * IPG);       // inodes count
        p32(blk, o + 4, totalBlocks);               // blocks count
        p32(blk, o + 8, totalBlocks / 20);          // reserved blocks
        p32(blk, o + 12, freeBlocks);
        p32(blk, o + 16, freeInodes);
        p32(blk, o + 20, 0);                        // first data block (4k)
        p32(blk, o + 24, 2);                        // log block size
        p32(blk, o + 28, 2);                        // log frag size
        p32(blk, o + 32, BPG);
        p32(blk, o + 36, BPG);
        p32(blk, o + 40, IPG);
        p32(blk, o + 44, now);                      // mtime
        p32(blk, o + 48, now);                      // wtime
        p16(blk, o + 52, 0);                        // mnt count
        p16(blk, o + 54, 0xFFFF);                   // max mnt count
        p16(blk, o + 56, 0xEF53);                   // magic
        p16(blk, o + 58, 1);                        // state clean
        p16(blk, o + 60, 1);                        // errors continue
        p16(blk, o + 62, 0);                        // minor rev
        p32(blk, o + 64, now);                      // last check
        p32(blk, o + 68, 0);                        // check interval
        p32(blk, o + 72, 0);                        // creator os linux
        p32(blk, o + 76, 1);                        // rev level dynamic
        p16(blk, o + 80, 0); p16(blk, o + 82, 0);   // reserved uid/gid
        p32(blk, o + 84, 11);                       // first inode
        p16(blk, o + 88, INODE_SIZE);
        p16(blk, o + 90, group);                    // block group nr
        p32(blk, o + 92, 0);                        // feature compat
        p32(blk, o + 96, 0x2);                      // incompat: filetype
        p32(blk, o + 100, 0x3);                     // ro compat: sparse super + large file
        System.arraycopy(uuid, 0, blk, o + 104, 16);
        byte[] lbl = label.getBytes();
        System.arraycopy(lbl, 0, blk, o + 120, Math.min(16, lbl.length));
    }

    private void fillGdt(byte[] blk, int gdtIndex) {
        for (int i = 0; i < BS / 32; i++) {
            int g = gdtIndex * (BS / 32) + i;
            if (g >= groups) break;
            int o = i * 32;
            long bmpOff = hasBackup(g) ? 1 + gdtBlocks() : 0;
            long base = (long) g * BPG;
            p32(blk, o + 0, base + bmpOff);                 // block bitmap
            p32(blk, o + 4, base + bmpOff + 1);             // inode bitmap
            p32(blk, o + 8, base + bmpOff + 2);             // inode table
            long groupBlocks = Math.min(BPG, totalBlocks - base);
            long usedInGroup = Math.min(groupMeta[g], groupBlocks)
                    + (g == 0 ? (withConf ? 3 : 2) : 0);
            p16(blk, o + 12, (int) Math.max(0, groupBlocks - usedInGroup));
            p16(blk, o + 14, IPG - (g == 0 ? (withConf ? 12 : 11) : 0));
            p16(blk, o + 16, g == 0 ? 2 : 0);               // used dirs
        }
    }

    private void fillBlockBitmap(byte[] blk, int g) {
        long groupBlocks = Math.min(BPG, totalBlocks - (long) g * BPG);
        for (long i = 0; i < groupMeta[g] && i < groupBlocks; i++)
            blk[(int) (i / 8)] |= (byte) (1 << (i % 8));
        if (g == 0) {
            for (long b = rootDirBlock; b <= (withConf ? confBlock : lostFoundBlock); b++)
                blk[(int) (b / 8)] |= (byte) (1 << (b % 8));
        }
        for (long i = groupBlocks; i < BPG; i++)
            blk[(int) (i / 8)] |= (byte) (1 << (i % 8));
    }

    private void fillInodeBitmap(byte[] blk, int g) {
        if (g == 0) {
            int used = withConf ? 12 : 11;
            for (int i = 0; i < used; i++) blk[i / 8] |= (byte) (1 << (i % 8));
        }
        for (int i = IPG; i < BS * 8; i++) blk[i / 8] |= (byte) (1 << (i % 8));
    }

    private void fillInodeTable(byte[] blk, int tableBlock) {
        int perBlock = BS / INODE_SIZE;
        for (int i = 0; i < perBlock; i++) {
            int ino = tableBlock * perBlock + i + 1;
            int o = i * INODE_SIZE;
            if (ino == 2) fillInode(blk, o, 0x41ED, BS, 3, rootDirBlock);
            else if (ino == 11) fillInode(blk, o, 0x41C0, BS, 2, lostFoundBlock);
            else if (ino == 12 && withConf)
                fillInode(blk, o, 0x81A4, 8, 1, confBlock);
        }
    }

    private void fillInode(byte[] blk, int o, int mode, long size, int links, long dataBlock) {
        long now = System.currentTimeMillis() / 1000;
        p16(blk, o + 0, mode);
        p16(blk, o + 2, 0);                 // uid
        p32(blk, o + 4, size);
        p32(blk, o + 8, now); p32(blk, o + 12, now); p32(blk, o + 16, now);
        p32(blk, o + 20, 0);                // dtime
        p16(blk, o + 24, 0);                // gid
        p16(blk, o + 26, links);
        p32(blk, o + 28, BS / 512);         // blocks (512 units)
        p32(blk, o + 32, 0);                // flags
        p32(blk, o + 40, dataBlock);        // block[0]
    }

    private void dirEntry(byte[] blk, int o, int ino, int recLen, String name, int type) {
        p32(blk, o, ino);
        p16(blk, o + 4, recLen);
        blk[o + 6] = (byte) name.length();
        blk[o + 7] = (byte) type;
        byte[] n = name.getBytes();
        System.arraycopy(n, 0, blk, o + 8, n.length);
    }

    private void fillRootDir(byte[] blk) {
        dirEntry(blk, 0, 2, 12, ".", 2);
        dirEntry(blk, 12, 2, 12, "..", 2);
        int o = 24;
        if (withConf) {
            dirEntry(blk, o, 12, 28, "persistence.conf", 1);
            o += 28;
        }
        dirEntry(blk, o, 11, BS - o, "lost+found", 2);
    }

    private void fillDotDir(byte[] blk, int self, int parent) {
        dirEntry(blk, 0, self, 12, ".", 2);
        dirEntry(blk, 12, parent, BS - 12, "..", 2);
    }

    private static void p16(byte[] b, int o, int v) {
        b[o] = (byte) v; b[o + 1] = (byte) (v >> 8);
    }
    private static void p32(byte[] b, int o, long v) {
        b[o] = (byte) v; b[o + 1] = (byte) (v >> 8);
        b[o + 2] = (byte) (v >> 16); b[o + 3] = (byte) (v >> 24);
    }
}
