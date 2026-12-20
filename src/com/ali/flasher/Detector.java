package com.ali.flasher;

import java.io.IOException;
import java.io.InputStream;
import java.util.List;

/**
 * Sniffs the chosen file and recommends mode + settings automatically:
 * Windows ISO -> UEFI file mode (FAT32), Linux ISO / raw image -> raw write,
 * compressed -> decompress on the fly, DMG -> honest limit unless raw.
 */
public class Detector {
    public static final String MODE_RAW = "raw";       // DD image mode
    public static final String MODE_WINDOWS = "windows";
    public static final String MODE_ISO = "iso";       // ISO file-copy mode

    public static class Result {
        public String kind;        // windows-iso, linux-iso, iso, raw-img, dmg, compressed, unknown
        public String osLabelAr, osLabelEn;
        public String mode = MODE_RAW;
        public String scheme = "MBR";     // for windows/format modes
        public String fs = "FAT32";
        public String target = "UEFI+BIOS";
        public String compression;        // gz/xz/... or null
        public String innerName;
        public long innerSize = -1;
        public boolean bootableLikely = true;
        public String noteAr = "", noteEn = "";
        public boolean unsupported = false;
        // OS profile ("تعريف"): short card + optimal settings + persistence.
        public String profileAr = "", profileEn = "";
        public boolean persistenceSupported = false;
        public String persistenceLabel = "";   // casper-rw | persistence
        public boolean persistenceConf = false;
        public boolean isohybrid = false;  // ISO9660 + MBR/GPT boot structure
        public boolean hasEfiBoot = false;
    }

    public static Result detect(Iso9660.Source src) {
        Result r = new Result();
        String name = src.name() == null ? "" : src.name();
        String lower = name.toLowerCase();
        try {
            byte[] head = Iso9660.readAt(src, 0, 1024);
            r.compression = head == null ? null : Streams.sniffCompression(head);
            if (r.compression != null) {
                if (r.compression.equals("7z") || r.compression.equals("zst")) {
                    r.kind = "compressed";
                    r.unsupported = true;
                    r.osLabelAr = "ملف مضغوط " + r.compression.toUpperCase();
                    r.osLabelEn = r.compression.toUpperCase() + " archive";
                    r.noteAr = "فكّ ضغطه أولًا ثم اختر الصورة الناتجة؛ هذا النوع لا يُفك داخل التطبيق.";
                    r.noteEn = "Extract it first, then pick the image inside; this type cannot be unpacked in-app.";
                    return r;
                }
                // Peek inside the decompressed stream.
                Streams.Opened o = Streams.openImage(src);
                r.innerName = o.innerName;
                r.innerSize = o.innerSize;
                byte[] innerHead = readN(o.in, 34816);
                o.in.close();
                String innerLower = (r.innerName == null ? lower : r.innerName.toLowerCase());
                classifyByNameAndMagic(r, innerLower, innerHead, true);
                r.noteAr = "سيُفك الضغط تلقائيًا أثناء الكتابة. " + r.noteAr;
                r.noteEn = "Decompressed automatically while writing. " + r.noteEn;
                return r;
            }
            // DMG trailer check (koly block at end)
            if (lower.endsWith(".dmg") && src.size() > 512) {
                byte[] tail = Iso9660.readAt(src, src.size() - 512, 512);
                if (tail != null && tail.length == 512 && tail[0] == 'k' && tail[1] == 'o' && tail[2] == 'l' && tail[3] == 'y') {
                    r.kind = "dmg";
                    r.osLabelAr = "صورة ماك DMG";
                    r.osLabelEn = "macOS DMG image";
                    r.unsupported = true;
                    r.bootableLikely = false;
                    r.noteAr = "أغلب ملفات DMG مضغوطة بصيغة خاصة بالماك ولا تُفلش مباشرة على فلاشة. حوّلها أولًا إلى IMG/ISO خام (مثلًا بـ dmg2img) ثم اختر الناتج. ملفات IMG الخام للماك تعمل هنا بالكتابة المباشرة.";
                    r.noteEn = "Most DMGs use Apple's compressed format and cannot be flashed directly. Convert to a raw IMG/ISO first (e.g. dmg2img), then pick the result. Raw macOS IMG files work here via raw write.";
                    return r;
                }
            }
            if (Iso9660.isIso(src)) {
                classifyIso(r, src, lower);
                return r;
            }
            classifyByNameAndMagic(r, lower, head, false);
            return r;
        } catch (IOException e) {
            r.kind = "unknown";
            r.osLabelAr = "ملف غير معروف";
            r.osLabelEn = "Unknown file";
            r.noteAr = "تعذّرت قراءة الملف: " + e.getMessage();
            r.noteEn = "Could not read file: " + e.getMessage();
            return r;
        }
    }

    static boolean isEfiLoader(String path) {
        String p = path.toLowerCase(java.util.Locale.ROOT);
        return p.equals("efi/boot/bootx64.efi") || p.equals("efi/boot/bootaa64.efi")
                || p.equals("efi/boot/bootia32.efi") || p.equals("efi/boot/bootarm.efi")
                || p.equals("efi/boot/bootriscv64.efi");
    }

    private static void classifyIso(Result r, Iso9660.Source src, String lower) {
        boolean windows = lower.contains("windows") || lower.contains("win11")
                || lower.contains("win10") || lower.contains("win7");
        boolean linuxHint = isLinuxName(lower);
        try {
            List<Iso9660.Entry> entries = Iso9660.list(src);
            BootReport report = BootReport.scan(src,entries);
            String media = Udf.present(src) ? "UDF" : "ISO9660";
            boolean hasBootmgr = false, hasSetup = false, hasSources = false;
            boolean hasLinuxDirs = false, hasEfi = false;
            long maxFile = 0;
            for (Iso9660.Entry e : entries) {
                String p = e.path.toLowerCase(java.util.Locale.ROOT);
                if (p.equals("bootmgr") || p.equals("bootmgr.efi")) hasBootmgr = true;
                if (p.equals("setup.exe")) hasSetup = true;
                if (p.startsWith("sources/")) hasSources = true;
                if (p.startsWith("casper/") || p.startsWith("live/") || p.startsWith("isolinux/")
                        || p.startsWith("arch/") || p.startsWith("boot/grub")) hasLinuxDirs = true;
                if (!e.dir && isEfiLoader(p)) hasEfi = true;
                if (!e.dir && e.size > maxFile) maxFile = e.size;
            }
            if (hasBootmgr && (hasSetup || hasSources)) windows = true;
            r.hasEfiBoot = hasEfi;
            // ISOHybrid: ISO9660 that also carries an MBR/GPT disk structure
            // (55AA signature + a partition entry, or protective GPT 0xEE),
            // so it can be written either as DD image or as copied files.
            try {
                byte[] mbr = Iso9660.readAt(src, 0, 512);
                if (mbr != null && mbr.length == 512 && (mbr[510] & 0xFF) == 0x55
                        && (mbr[511] & 0xFF) == 0xAA) {
                    for (int e = 446; e < 510; e += 16) {
                        int type = mbr[e + 4] & 0xFF;
                        long start = (mbr[e + 8] & 0xFFL)
                                | ((mbr[e + 9] & 0xFFL) << 8)
                                | ((mbr[e + 10] & 0xFFL) << 16)
                                | ((mbr[e + 11] & 0xFFL) << 24);
                        if (type != 0 && start > 0) { r.isohybrid = true; break; }
                    }
                }
            } catch (IOException ignored) { }
            if (windows) {
                r.kind = "windows-iso";
                r.osLabelAr = "ويندوز ISO";
                r.osLabelEn = "Windows ISO";
                r.mode = MODE_WINDOWS;
                r.scheme = "MBR";
                r.fs = "FAT32";
                r.target = "UEFI";
                if (maxFile > 0xFFFFFFFFL) {
                    r.noteAr = "سيُقسّم ملف install.wim الكبير تلقائيًا إذا كانت صيغته مدعومة. يتوقف الفحص قبل المسح إذا تعذّر تخزين أحد الملفات على FAT32.";
                    r.noteEn = "Supported large install.wim files split automatically. Preflight stops before erasing if any file cannot fit FAT32.";
                } else {
                    r.noteAr = "وضع ويندوز: تُهيأ الفلاشة FAT32 وتُنسخ ملفات التثبيت لتقلع UEFI. الكتابة المباشرة Raw لا تُقلع ويندوز.";
                    r.noteEn = "Windows mode: the drive is formatted FAT32 and setup files are copied for UEFI boot. Raw write does not boot Windows.";
                }
                r.noteAr = media + " • " + report.text(true) + "\n" + r.noteAr;
                r.noteEn = media + " • " + report.text(false) + "\n" + r.noteEn;
                return;
            }
            r.kind = linuxHint || hasLinuxDirs ? "linux-iso" : "iso";
            r.osLabelAr = linuxHint || hasLinuxDirs ? "لينكس ISO" : "صورة ISO";
            r.osLabelEn = linuxHint || hasLinuxDirs ? "Linux ISO" : "ISO image";
            r.mode = MODE_RAW;
            r.target = hasEfi ? "UEFI+BIOS" : "BIOS";
            if (r.isohybrid) {
                r.noteAr = "صورة ISOHybrid: اختر وضع الكتابة تحت اختيار الملف — DD صورة قرص خام، أو ISO نسخ ملفات مع قسم حفظ اختياري.";
                r.noteEn = "ISOHybrid image: choose the write mode under Boot selection — DD raw disk image, or ISO file copy with optional persistence partition.";
            } else {
                r.noteAr = "كتابة مباشرة Raw: تُنسخ الصورة كما هي على الفلاشة وتقلع مثل القرص.";
                r.noteEn = "Raw write: the image is copied as-is and boots like a disc.";
            }
            applyProfile(r, lower);
            r.noteAr = media + " • " + report.text(true) + "\n" + r.noteAr;
            r.noteEn = media + " • " + report.text(false) + "\n" + r.noteEn;
        } catch (IOException e) {
            r.kind = "iso";
            r.osLabelAr = "صورة ISO";
            r.osLabelEn = "ISO image";
            r.mode = windows ? MODE_WINDOWS : MODE_RAW;
            r.noteAr = "تعذرت قراءة شجرة الملفات وفحص EFI. " + e.getMessage();
            r.noteEn = "Unable to read image directories or inspect EFI. " + e.getMessage();
        }
    }

    private static void classifyByNameAndMagic(Result r, String lower, byte[] head, boolean inner) {
        boolean gpt = head != null && head.length >= 515
                && head[512] == 'E' && head[513] == 'F' && head[514] == 'I';
        boolean mbr = head != null && head.length > 511
                && (head[510] & 0xFF) == 0x55 && (head[511] & 0xFF) == 0xAA;
        boolean fat = head != null && head.length > 90
                && new String(head, 82, 5).equals("FAT32");
        boolean exfat = head != null && head.length > 11
                && new String(head, 3, 5).equals("EXFAT");
        boolean ntfs = head != null && head.length > 11
                && new String(head, 3, 4).equals("NTFS");
        boolean isoMagic = head != null && head.length > 32774
                && head[32769] == 'C' && head[32770] == 'D'
                && head[32771] == '0' && head[32772] == '0'
                && head[32773] == '1';
        if (isoMagic && mbr) {
            for (int e = 446; e < 510 && head.length > e + 12; e += 16) {
                if ((head[e + 4] & 0xFF) != 0) { r.isohybrid = true; break; }
            }
        }
        if (isoMagic && !lower.contains("windows")) {
            r.kind = isLinuxName(lower) ? "linux-iso" : "iso";
            r.osLabelAr = isLinuxName(lower) ? "لينكس ISO" : "صورة ISO";
            r.osLabelEn = isLinuxName(lower) ? "Linux ISO" : "ISO image";
            r.mode = MODE_RAW;
            applyProfile(r, lower);
            if (r.isohybrid) {
                r.noteAr = "صورة ISOHybrid مضغوطة: وضع DD يفكها ويكتبها خامًا؛ وضع ISO يحتاج ملف ISO غير مضغوط لنسخ ملفاته.";
                r.noteEn = "Compressed ISOHybrid: DD mode unpacks and raw-writes it; ISO mode needs the plain uncompressed ISO to copy its files.";
            }
            return;
        }

        if (lower.contains("windows") && (lower.endsWith(".iso") || inner)) {
            r.kind = "windows-iso";
            r.osLabelAr = "ويندوز"; r.osLabelEn = "Windows";
            r.mode = MODE_WINDOWS; r.target = "UEFI";
            r.noteAr = "وضع ويندوز UEFI على FAT32.";
            r.noteEn = "Windows UEFI mode on FAT32.";
            return;
        }
        if (lower.endsWith(".dmg")) {
            r.kind = "dmg";
            r.osLabelAr = "صورة ماك DMG (خام)"; r.osLabelEn = "macOS DMG (raw)";
            r.mode = MODE_RAW;
            r.noteAr = "لا توجد بصمة DMG مضغوطة؛ ستُكتب كصورة خام.";
            r.noteEn = "No compressed-DMG signature; written as a raw image.";
            return;
        }
        r.kind = "raw-img";
        r.mode = MODE_RAW;
        if (isLinuxName(lower)) {
            r.osLabelAr = "لينكس (صورة خام)"; r.osLabelEn = "Linux (raw image)";
        } else if (lower.contains("macos") || lower.contains("darwin") || lower.contains("osx")) {
            r.osLabelAr = "ماك (صورة خام)"; r.osLabelEn = "macOS (raw image)";
            r.target = "UEFI";
        } else if (lower.contains("raspberry") || lower.contains("raspbian") || lower.contains("retropie")) {
            r.osLabelAr = "راسبيري باي"; r.osLabelEn = "Raspberry Pi";
            r.target = "—";
        } else if (lower.contains("chromeos") || lower.contains("chromiumos")) {
            r.osLabelAr = "كروم أو إس"; r.osLabelEn = "ChromeOS";
        } else if (lower.contains("android") || lower.contains("bliss")) {
            r.osLabelAr = "أندرويد x86"; r.osLabelEn = "Android-x86";
        } else {
            r.osLabelAr = "صورة خام"; r.osLabelEn = "Raw image";
        }
        if (gpt) { r.scheme = "GPT"; r.target = "UEFI"; }
        else if (mbr) { r.scheme = "MBR"; }
        applyProfile(r, lower);
        if (fat) r.fs = "FAT32";
        else if (exfat) r.fs = "exFAT";
        else if (ntfs) r.fs = "NTFS";
        r.noteAr = "كتابة مباشرة Raw قطاعًا بقطاع، مناسبة لصور IMG وأنظمة لينكس والماك الخام.";
        r.noteEn = "Raw sector-by-sector write, right for IMG and raw Linux/macOS images.";
    }

    /** OS profiles: name -> family, persistence support, short card. */
    private static void applyProfile(Result r, String lower) {
        String[][] ubuntu = {
            {"ubuntu", "أوبونتو", "Ubuntu"}, {"kubuntu", "كوبونتو", "Kubuntu"},
            {"xubuntu", "زوبونتو", "Xubuntu"}, {"lubuntu", "لوبونتو", "Lubuntu"},
            {"mint", "لينكس منت", "Linux Mint"}, {"pop-os", "بوب أو إس", "Pop!_OS"},
            {"popos", "بوب أو إس", "Pop!_OS"}, {"zorin", "زورين", "Zorin OS"},
            {"elementary", "إليمنتري", "elementary OS"}, {"neon", "كي دي إي نيون", "KDE neon"}};
        String[][] debian = {
            {"kodachi", "كوداتشي", "Kodachi"}, {"debian", "ديبيان", "Debian"},
            {"kali", "كالي", "Kali"}, {"tails", "تيلز", "Tails"},
            {"parrot", "باروت", "Parrot"}, {"mx-", "إم إكس", "MX Linux"},
            {"antix", "أنتي إكس", "antiX"}, {"devuan", "ديفوان", "Devuan"}};
        String[][] other = {
            {"archlinux", "آرتش", "Arch"}, {"manjaro", "مانجارو", "Manjaro"},
            {"endeavour", "إنديفور", "EndeavourOS"}, {"garuda", "غارودا", "Garuda"},
            {"fedora", "فيدورا", "Fedora"}, {"opensuse", "أوبن سوزي", "openSUSE"},
            {"suse", "سوزي", "SUSE"}, {"centos", "سنت أو إس", "CentOS"},
            {"rocky", "روكي", "Rocky"}, {"alma", "ألما", "AlmaLinux"},
            {"freebsd", "فري بي إس دي", "FreeBSD"}, {"openbsd", "أوبن بي إس دي", "OpenBSD"},
            {"netbsd", "نت بي إس دي", "NetBSD"}, {"proxmox", "بروكسموكس", "Proxmox"},
            {"truenas", "ترو ناس", "TrueNAS"}, {"opnsense", "أوبن سنس", "OPNsense"},
            {"pfsense", "بي إف سنس", "pfSense"}, {"gparted", "جي بارتد", "GParted Live"},
            {"clonezilla", "كلونزيلا", "Clonezilla"}, {"rescuezilla", "ريسكيوزيلا", "Rescuezilla"},
            {"memtest", "ميم تست", "MemTest86"}, {"hiren", "هيرنز", "Hiren's BootCD"},
            {"freedos", "فري دوس", "FreeDOS"}, {"ventoy", "فنتوي", "Ventoy"},
            {"raspberry", "راسبيري باي", "Raspberry Pi"}, {"raspbian", "راسبريان", "Raspbian"},
            {"armbian", "آرمبيان", "Armbian"}, {"dietpi", "دايت باي", "DietPi"},
            {"retropie", "ريترو باي", "RetroPie"}, {"chromeos", "كروم أو إس", "ChromeOS"},
            {"chromiumos", "كروميوم أو إس", "ChromiumOS"}, {"bliss", "بليس أو إس", "BlissOS"},
            {"android", "أندرويد x86", "Android-x86"}, {"macos", "ماك أو إس", "macOS"},
            {"darwin", "ماك أو إس", "macOS"}, {"osx", "ماك أو إس", "macOS"}};
        for (String[] e : ubuntu) if (lower.contains(e[0])) {
            r.osLabelAr = e[1]; r.osLabelEn = e[2];
            r.persistenceSupported = true; r.persistenceLabel = "casper-rw";
            r.profileAr = "عائلة أوبونتو: Raw أو متعدد، وحفظ Persistence بملصق casper-rw.";
            r.profileEn = "Ubuntu family: Raw or multi-boot; persistence label casper-rw.";
            return;
        }
        for (String[] e : debian) if (lower.contains(e[0])) {
            r.osLabelAr = e[1]; r.osLabelEn = e[2];
            r.persistenceSupported = true; r.persistenceLabel = "persistence";
            r.persistenceConf = true;
            r.profileAr = "عائلة ديبيان: Raw أو متعدد، وحفظ Persistence بملصق persistence مع persistence.conf.";
            r.profileEn = "Debian family: Raw or multi-boot; persistence label + persistence.conf.";
            return;
        }
        for (String[] e : other) if (lower.contains(e[0])) {
            r.osLabelAr = e[1]; r.osLabelEn = e[2];
            r.profileAr = "بروفايل جاهز: كتابة Raw مفردة أو ضمن متعدد الأنظمة؛ الحفظ الدائم غير مضمون لهذا النظام.";
            r.profileEn = "Ready profile: single Raw write or multi-boot; persistence not guaranteed for this OS.";
            if (e[0].contains("bsd") || e[0].contains("sense") || e[0].equals("truenas")
                    || e[0].equals("proxmox"))
                r.profileAr = "نظام BSD/خوادم: Raw مفرد أو متعدد، إقلاع UEFI+BIOS غالبًا.";
            if (e[0].contains("raspberry") || e[0].contains("armbian") || e[0].contains("dietpi"))
                r.profileAr = "صورة ARM لبطاقة/فلاشة: كتابة Raw مباشرة، لا تقلع على كمبيوتر x86.";
            return;
        }
    }

    private static boolean isLinuxName(String lower) {
        String[] hints = {"ubuntu", "debian", "kodachi", "archlinux", "arch-", "fedora",
                "mint", "pop-os", "popos", "kali", "tails", "manjaro", "opensuse", "suse",
                "centos", "rocky", "alma", "endeavour", "garuda", "zorin", "elementary",
                "linux", "freebsd", "openbsd", "netbsd", "proxmox", "truenas", "opnsense",
                "pfsense", "ventoy", "memtest", "gparted", "clonezilla", "rescuezilla",
                "hiren", "freedos", "raspberry", "raspbian", "armbian", "dietpi"};
        for (String h : hints) if (lower.contains(h)) return true;
        return false;
    }

    private static byte[] readN(InputStream in, int n) throws IOException {
        byte[] buf = new byte[n];
        int got = 0;
        while (got < n) {
            int r = in.read(buf, got, n - got);
            if (r < 0) break;
            got += r;
        }
        if (got == n) return buf;
        byte[] out = new byte[got];
        System.arraycopy(buf, 0, out, 0, got);
        return out;
    }
}
