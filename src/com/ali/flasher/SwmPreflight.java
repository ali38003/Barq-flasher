package com.ali.flasher;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Check Windows Setup's split image names and WIM headers before touching the target.
 * Does not decompress, authenticate, or check the data streams inside each part. */
public final class SwmPreflight {
    private SwmPreflight() {}

    public static void validate(Iso9660.Source src, List<Iso9660.Entry> entries) throws IOException {
        Set<Integer> seen = new HashSet<Integer>();
        byte[] guid = null;
        int total = 0;
        long size = src.size();
        for (Iso9660.Entry e : entries) {
            String name = e.path.toLowerCase(Locale.ROOT);
            if (!name.startsWith("sources/install") || !name.endsWith(".swm")
                    || name.indexOf('/', 8) >= 0) continue;
            // WIM header: signature, header length, GUID and two 16-bit part counters.
            if (e.dir || e.size < 208 || e.extent < 0 || e.extent > Long.MAX_VALUE / 2048
                    || (size > 0 && e.parts == null && e.extent * 2048 + e.embeddedOffset > size - e.size))
                throw new IOException("Invalid or truncated SWM extent: " + e.path);
            byte[] raw = new byte[44];
            try (java.io.DataInputStream input = new java.io.DataInputStream(Iso9660.openEntry(src,e))) {
                input.readFully(raw);
            }
            ByteBuffer h = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN);
            if (h.getLong(0) != 0x0000004d4957534dL || h.getInt(8) < 208 || h.getInt(8) > e.size)
                throw new IOException("Invalid MSWIM header: " + e.path);
            int part = h.getShort(40) & 0xffff;
            int count = h.getShort(42) & 0xffff;
            String expected = "sources/install" + (part == 1 ? "" : Integer.toString(part)) + ".swm";
            if (part < 1 || part > count || !expected.equals(name) || !seen.add(part))
                throw new IOException("Invalid or duplicate SWM part: " + e.path);
            byte[] id = Arrays.copyOfRange(raw, 24, 40);
            if (guid != null && (total != count || !Arrays.equals(guid, id)))
                throw new IOException("Mismatched SWM set: " + e.path);
            guid = id;
            total = count;
        }
        if (seen.size() != total)
            throw new IOException("Incomplete SWM set: found " + seen.size() + " of " + total);
    }
}
