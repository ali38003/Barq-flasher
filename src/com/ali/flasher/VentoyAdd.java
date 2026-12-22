package com.ali.flasher;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Detect an existing Ventoy drive and add/remove systems in place,
 * without formatting or touching what's already there.
 */
public class VentoyAdd {
    public static class Existing {
        public boolean isVentoy;
        public long partitionStart;
        public long freeBytes = -1;   // -1 = unknown
        public long partitionBytes;
        // Drive-scan info (filled whether Ventoy or not):
        public long capacityBytes;
        public String scheme;         // MBR / GPT / null
        public String fsName;         // exFAT / FAT32 / NTFS / ext / null
        public String volumeLabel;
        public final List<String> images = new ArrayList<String>();
        public final List<Long> imageSizes = new ArrayList<Long>();
        public final List<String> backends = new ArrayList<String>();
        public String ventoyJson;
    }

    private static final String[] IMAGE_EXTS =
            {".iso", ".img", ".vhd", ".vhdx", ".vmdk", ".wim", ".efi"};

    public static boolean isImageName(String name) {
        String n = name.toLowerCase();
        for (String e : IMAGE_EXTS) if (n.endsWith(e)) return true;
        return false;
    }

    private static long g64(byte[] b, int o) {
        long v = 0;
        for (int i = 7; i >= 0; i--) v = (v << 8) | (b[o + i] & 0xFFL);
        return v;
    }

    private static boolean hasVentoyDir(Part p) {
        try { return p.editor != null && p.editor.hasDir("ventoy"); }
        catch (Exception e) { return false; }
    }

    private static class Part {
        long start, sectors;
        boolean efi;
        String name;
        String fs, label;
        long free = -1;
        ExFatEditor editor;
    }

    /** Detect the file system at a partition start; fills fs/label/free. */
    private static void detectFs(BlockIO io, Part p) {
        try {
            byte[] boot = new byte[512];
            io.read(p.start, boot, 0, 512);
            String oem = new String(boot, 3, 8, "US-ASCII");
            if ("EXFAT   ".equals(oem)) {
                p.fs = "exFAT";
                try {
                    p.editor = ExFatEditor.open(io, p.start);
                    if (p.editor != null) {
                        p.label = p.editor.volumeLabel();
                        p.free = p.editor.freeBytes();
                    }
                } catch (Exception ignored) { }
                return;
            }
            if ("NTFS    ".equals(oem)) { p.fs = "NTFS"; return; }
            String fat32 = new String(boot, 82, 8, "US-ASCII").trim();
            String fat16 = new String(boot, 54, 8, "US-ASCII").trim();
            if (fat32.startsWith("FAT32") || fat16.startsWith("FAT")) {
                p.fs = fat32.startsWith("FAT32") ? "FAT32" : fat16;
                p.label = new String(boot, 71, 11, "US-ASCII").trim();
                int spc = boot[13] & 0xFF;
                int fsInfo = (boot[48] & 0xFF) | ((boot[49] & 0xFF) << 8);
                if (spc > 0 && fsInfo > 0 && fsInfo < 64) {
                    byte[] info = new byte[512];
                    io.read(p.start + fsInfo, info, 0, 512);
                    long freeClusters = ExFatEditor.g32(info, 488);
                    if (freeClusters != 0xFFFFFFFFL)
                        p.free = freeClusters * spc * 512L;
                }
                return;
            }
            // ext2/3/4 superblock magic at partition byte offset 1080.
            byte[] sb = new byte[512];
            io.read(p.start + 2, sb, 0, 512);
            if ((sb[56] & 0xFF) == 0x53 && (sb[57] & 0xFF) == 0xEF) {
                p.fs = "ext2/3/4";
                p.label = new String(sb, 120, 16, "UTF-8").trim();
                return;
            }
            // ISO9660 primary volume descriptor at sector 16.
            byte[] iso = new byte[512];
            io.read(p.start + 16, iso, 0, 512);
            if ("CD001".equals(new String(iso, 1, 5, "US-ASCII")))
                p.fs = "ISO9660";
        } catch (Exception ignored) { }
    }

    /**
     * Probe the connected drive alone (no file needed): capacity,
     * scheme, main partition file system/label/free space, and — when
     * it is a Ventoy drive — its existing systems.
     */
    public static Existing probe(BlockIO io) throws IOException {
        Existing ex = new Existing();
        ex.capacityBytes = io.totalBlocks() * (long) io.blockSize();
        if (io.blockSize() != 512) return ex;
        List<Part> parts = new ArrayList<Part>();
        boolean hasEfi = false;
        byte[] mbr = new byte[512];
        io.read(0, mbr, 0, 512);
        boolean hasTable = (mbr[510] & 0xFF) == 0x55
                && (mbr[511] & 0xFF) == 0xAA;
        boolean protective = false;
        if (hasTable) {
            ex.scheme = "MBR";
            for (int i = 0; i < 4; i++) {
                int e = 446 + i * 16;
                int type = mbr[e + 4] & 0xFF;
                long start = ExFatEditor.g32(mbr, e + 8);
                long sectors = ExFatEditor.g32(mbr, e + 12);
                if (type == 0 || sectors == 0) continue;
                if (type == 0xEE) { protective = true; continue; }
                Part p = new Part();
                p.start = start; p.sectors = sectors;
                p.efi = type == 0xEF;
                if (p.efi) hasEfi = true;
                parts.add(p);
            }
        }
        if (protective) {
            ex.scheme = "GPT";
            parts.clear();
            byte[] hdr = new byte[512];
            io.read(1, hdr, 0, 512);
            if ("EFI PART".equals(new String(hdr, 0, 8, "US-ASCII"))) {
                byte[] entries = new byte[32 * 512];
                io.read(2, entries, 0, entries.length);
                for (int i = 0; i < 128; i++) {
                    int e = i * 128;
                    boolean empty = true;
                    for (int j = 0; j < 16; j++)
                        if (entries[e + j] != 0) empty = false;
                    if (empty) continue;
                    long start = g64(entries, e + 32);
                    long end = g64(entries, e + 40);
                    if (start <= 0 || end < start) continue;
                    Part p = new Part();
                    p.start = start; p.sectors = end - start + 1;
                    // EFI System Partition GUID C12A7328 (LE: 28 73 2A C1)
                    p.efi = (entries[e] & 0xFF) == 0x28
                            && (entries[e + 1] & 0xFF) == 0x73
                            && (entries[e + 2] & 0xFF) == 0x2A
                            && (entries[e + 3] & 0xFF) == 0xC1;
                    if (p.efi) hasEfi = true;
                    StringBuilder nm = new StringBuilder();
                    for (int k = 0; k < 36; k++) {
                        int ch = (entries[e + 56 + k * 2] & 0xFF)
                                | ((entries[e + 57 + k * 2] & 0xFF) << 8);
                        if (ch == 0) break;
                        nm.append((char) ch);
                    }
                    p.name = nm.toString();
                    parts.add(p);
                }
            }
        }
        if (parts.isEmpty()) {
            // Superfloppy / raw image: file system at sector 0.
            Part p = new Part();
            p.start = 0;
            p.sectors = io.totalBlocks();
            detectFs(io, p);
            ex.fsName = p.fs;
            ex.volumeLabel = p.label;
            ex.freeBytes = p.free;
            ex.partitionBytes = ex.capacityBytes;
            return ex;
        }
        for (Part p : parts) if (!p.efi) detectFs(io, p);
        // Main partition: Ventoy exFAT first, then largest known FS,
        // then largest non-EFI partition.
        Part main = null;
        for (Part p : parts) {
            if (p.efi || p.editor == null) continue;
            if ("Ventoy".equalsIgnoreCase(p.label) || hasVentoyDir(p)
                    || "Ventoy".equalsIgnoreCase(p.name)) { main = p; break; }
        }
        if (main == null)
            for (Part p : parts)
                if (!p.efi && p.fs != null
                        && (main == null || p.sectors > main.sectors)) main = p;
        if (main == null)
            for (Part p : parts)
                if (!p.efi && (main == null || p.sectors > main.sectors)) main = p;
        if (main == null) main = parts.get(0);
        ex.partitionStart = main.start;
        ex.partitionBytes = main.sectors * 512L;
        ex.fsName = main.fs;
        ex.volumeLabel = main.label != null && !main.label.isEmpty()
                ? main.label : main.name;
        ex.freeBytes = main.free;
        // Ventoy? exFAT data partition + EFI partition / label / dir.
        if (main.editor != null && (hasEfi
                || "Ventoy".equalsIgnoreCase(main.label)
                || hasVentoyDir(main))) {
            ex.isVentoy = true;
            ex.freeBytes = main.editor.freeBytes();
            ex.partitionBytes = main.editor.partitionBytes();
            for (ExFatEditor.Entry e : main.editor.list(""))
                if (!e.dir && isImageName(e.name)) {
                    ex.images.add(e.name);
                    ex.imageSizes.add(e.size);
                }
            for (ExFatEditor.Entry e : main.editor.list("persistence"))
                if (!e.dir) ex.backends.add(e.name);
            byte[] json = main.editor.readSmall("ventoy", "ventoy.json");
            ex.ventoyJson = json == null ? null : new String(json, "UTF-8");
        }
        return ex;
    }

    /**
     * Add systems to an existing Ventoy drive, free space only.
     * Existing images/backends/json entries are preserved and merged.
     */
    public static void addSystems(BlockIO io, List<MultiEngine.Item> items,
                                  Progress prog) throws Exception {
        Existing ex = probe(io);
        if (!ex.isVentoy) throw new IOException(S.t(
                "هذه الفلاشة ليست Ventoy. استخدم «ابدأ المتعدد» لتهيئتها أول مرة (يمسحها)، أو اختر فلاشة Ventoy جاهزة للإضافة بدون مسح.",
                "This drive is not Ventoy. Use Start multi-boot to create it first (erases), or pick an existing Ventoy drive to add without erasing."));
        ExFatEditor ed = ExFatEditor.open(io, ex.partitionStart);

        long[] overall = new long[1];
        byte[] boot = new byte[512];
        io.read(ex.partitionStart, boot, 0, boot.length);
        int shift = boot[109] & 0xff;
        if (shift > 16) throw new IOException("invalid exFAT cluster size");
        List<String> existing = new ArrayList<String>();
        for (ExFatEditor.Entry entry : ed.list("")) existing.add(entry.name);
        MultiEngine.Plan plan = MultiEngine.plan(items, existing, ed.freeBytes(),
                512L << shift, false, prog);
        long overallTotal = plan.total;

        // Only our simple persistence schema can be regenerated losslessly.
        boolean updateConfig = false;
        for (MultiEngine.Item it : items)
            if (it.persistenceBytes > 0 && !it.encryptPersistence) updateConfig = true;
        List<String[]> registrations = new ArrayList<String[]>();
        if (updateConfig && ed.find("ventoy", "ventoy.json") != null) {
            registrations = parseRegistrations(ex.ventoyJson);
            if (ex.ventoyJson == null ||
                    !ex.ventoyJson.trim().equals(buildJson(registrations).trim()))
                throw new IOException(S.t("تعذر دمج إعدادات Ventoy المخصصة بأمان. أضف الصورة بلا حفظ.",
                        "Cannot safely merge custom Ventoy settings. Add the image without persistence."));
        }

        for (int i = 0; i < items.size(); i++) {
            MultiEngine.Item it = items.get(i);
            String outName = plan.names.get(i);
            MultiEngine.checkCancelled(prog);
            try (InputStream in = Streams.openImage(it.src).in) {
                MultiEngine.checkCancelled(prog);
                ed.addFile("", outName, plan.sizes.get(i), in, prog, overall, overallTotal);
                if (in.read() != -1) throw new IOException("image grew during copy: " + outName);
            }
            if (it.persistenceBytes > 0) {
                ed.ensureDir("persistence");
                String base = outName.replaceAll("\\.[^.]+$", "");
                boolean debian = MultiEngine.isDebianFamily(outName);
                String lbl = it.persistenceLabel != null && !it.persistenceLabel.isEmpty()
                        ? it.persistenceLabel : (debian ? "persistence" : "casper-rw");
                boolean conf = it.persistenceLabel != null ? it.persistenceConf : debian;
                Ext2Image ext2 = new Ext2Image(it.persistenceBytes, lbl, conf);
                if (it.encryptPersistence) {
                    if (it.pin == null || it.pin.length == 0)
                        throw new IOException(S.t("تشفير الحفظ يحتاج رقمًا سريًا",
                                "Encrypted persistence needs a PIN"));
                    Crypto.EncryptingStream enc =
                            new Crypto.EncryptingStream(ext2, ext2.size(), it.pin);
                    ed.addFile("persistence", base + ".dat.enc", enc.totalSize,
                            enc, prog, overall, overallTotal);
                    enc.close();
                } else {
                    ed.addFile("persistence", base + ".dat", ext2.size(),
                            ext2, prog, overall, overallTotal);
                    ext2.close();
                    registrations.add(new String[]{"/" + outName,
                            "/persistence/" + base + ".dat"});
                }
            }
        }
        if (updateConfig) {
            ed.ensureDir("ventoy");
            ed.addBytes("ventoy", "ventoy.json",
                    buildJson(registrations).getBytes("UTF-8"));
        }
        ed.commit();
        if (prog != null) prog.onProgress("multi", overallTotal, overallTotal);
    }

    /** Delete one existing image + its persistence backend + json entry. */
    public static void deleteSystem(BlockIO io, String imageName, Progress prog)
            throws Exception {
        Existing ex = probe(io);
        if (!ex.isVentoy) throw new IOException(S.t(
                "هذه الفلاشة ليست Ventoy", "This drive is not Ventoy"));
        ExFatEditor ed = ExFatEditor.open(io, ex.partitionStart);
        MultiEngine.checkCancelled(prog);
        List<String[]> regs = parseRegistrations(ex.ventoyJson);
        if (ed.find("ventoy", "ventoy.json") != null && (ex.ventoyJson == null ||
                !ex.ventoyJson.trim().equals(buildJson(regs).trim())))
            throw new IOException(S.t("توقف الحذف لحماية إعدادات Ventoy المخصصة.",
                    "Deletion stopped to preserve custom Ventoy settings."));
        if (ed.find("", imageName) == null) throw new IOException("image not found");
        if (prog != null) prog.onProgress("multi|" + imageName, 0, 1);
        ed.deleteFile("", imageName);
        String base = imageName.replaceAll("\\.[^.]+$", "");
        ed.deleteFile("persistence", base + ".dat");
        ed.deleteFile("persistence", base + ".dat.enc");
        List<String[]> kept = new ArrayList<String[]>();
        for (String[] r : regs)
            if (!r[0].equalsIgnoreCase("/" + imageName)) kept.add(r);
        if (!kept.isEmpty()) {
            ed.ensureDir("ventoy");
            ed.addBytes("ventoy", "ventoy.json", buildJson(kept).getBytes("UTF-8"));
        } else {
            ed.deleteFile("ventoy", "ventoy.json");
        }
        ed.commit();
        if (prog != null) prog.onProgress("multi", 1, 1);
    }

    static List<String[]> parseRegistrations(String json) {
        List<String[]> out = new ArrayList<String[]>();
        if (json == null) return out;
        Matcher m = Pattern.compile(
                "\"image\"\\s*:\\s*\"([^\"]+)\"\\s*,\\s*\"backend\"\\s*:\\s*\"([^\"]+)\"")
                .matcher(json);
        while (m.find()) out.add(new String[]{m.group(1), m.group(2)});
        return out;
    }

    static String buildJson(List<String[]> registrations) {
        StringBuilder json = new StringBuilder("{\n    \"persistence\": [\n");
        for (int i = 0; i < registrations.size(); i++) {
            if (i > 0) json.append(",\n");
            json.append("        { \"image\": \"").append(registrations.get(i)[0])
                .append("\", \"backend\": \"").append(registrations.get(i)[1])
                .append("\" }");
        }
        json.append("\n    ]\n}\n");
        return json.toString();
    }
}
