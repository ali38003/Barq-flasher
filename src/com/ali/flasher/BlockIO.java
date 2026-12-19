package com.ali.flasher;

import java.io.IOException;

/** Random-access block device abstraction (USB flash drive, or a file in tests). */
public interface BlockIO {
    int blockSize();
    long totalBlocks();
    /** len must be a multiple of blockSize(). */
    void write(long lba, byte[] buf, int off, int len) throws IOException;
    void read(long lba, byte[] buf, int off, int len) throws IOException;
    void sync() throws IOException;
    String displayName();
    void close();
}
