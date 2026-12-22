package com.ali.flasher;

/** Bilingual strings. Arabic is the primary language; English is one tap away. */
public class S {
    public static boolean ar = true;

    public static String t(String arabic, String english) {
        return ar ? arabic : english;
    }

    public static String appName() { return "BARQ - Flasher & info"; }
    public static String tagline() {
        return t("فلّش أي نظام من جوالك، بدون روت", "Flash any OS from your phone, no root");
    }
    public static String stepFile() { return t("١ · اختر الملف", "1 · Choose file"); }
    public static String stepDrive() { return t("٢ · وصّل الفلاشة", "2 · Plug the drive"); }
    public static String stepFlash() { return t("٣ · فلّش", "3 · Flash"); }
    public static String pickFile() { return t("📁 اختيار ملف ISO / IMG", "📁 Pick ISO / IMG file"); }
    public static String noFile() { return t("لم تختر ملفًا بعد", "No file chosen yet"); }
    public static String autoSettings() { return t("⚙️ إعدادات تلقائية حسب الملف", "⚙️ Auto settings for this file"); }
    public static String manual() { return t("⚙️ إعدادات متقدمة — التقسيم والإقلاع", "⚙️ Advanced — partitioning & boot"); }
    public static String advancedHint() {
        return t("تلقائي يقترح، وأنت تغيّر بحرية. التفاصيل في «شرح بسيط».",
                 "Auto suggests; change freely. Details in Simple guide.");
    }
    public static String effective() { return t("الفعّال الآن", "Effective now"); }
    public static String pinLength() { return t("طول الرقم السري", "PIN length"); }
    public static String digits(int n) { return t(n + " أرقام", n + " digits"); }
    public static String mode() { return t("الوضع", "Mode"); }
    public static String scheme() { return t("تقسيم القرص", "Partition scheme"); }
    public static String fs() { return t("نظام الملفات", "File system"); }
    public static String target() { return t("الإقلاع", "Boot target"); }
    public static String auto() { return t("تلقائي", "Auto"); }
    public static String modeRaw() { return t("كتابة مباشرة Raw", "Raw write"); }
    public static String modeWindows() { return t("ويندوز UEFI (FAT32)", "Windows UEFI (FAT32)"); }
    public static String modeIso() { return t("ISO (نسخ ملفات)", "ISO (file copy)"); }
    public static String modeDd() { return t("DD (صورة قرص خام)", "DD (raw disk image)"); }
    public static String hybridTitle() {
        return t("🖼️ صورة ISOHybrid — اختر وضع الكتابة", "🖼️ ISOHybrid image — choose write mode");
    }
    public static String hybridIsoDesc() {
        return t("ISO: ملفات ظاهرة + قسم حفظ اختياري، إقلاع UEFI.",
                 "ISO: visible files + optional persistence, UEFI boot.");
    }
    public static String hybridDdDesc() {
        return t("DD: كتابة خام كما هي، UEFI+BIOS، بدون حفظ.",
                 "DD: raw write as-is, UEFI+BIOS, no persistence.");
    }
    public static String hybridRecommend() {
        return t("⭐ DD للإقلاع المضمون، ISO للملفات/الحفظ.",
                 "⭐ DD for sure boot; ISO for files/persistence.");
    }
    public static String noDrive() {
        return t("وصّل فلاشة USB أو قارئ SD", "Plug a USB drive or SD reader");
    }
    public static String grantUsb() { return t("السماح بالوصول للفلاشة", "Allow USB access"); }
    public static String driveReady() { return t("جاهزة", "Ready"); }
    public static String flashBtn() { return t("⚡ ابدأ التفليش", "⚡ Start flashing"); }
    public static String verifyOpt() { return t("تحقق بعد الكتابة", "Verify after writing"); }
    public static String hashOpt() { return t("فحص SHA-256 قبل", "SHA-256 check first"); }
    public static String cancel() { return t("إلغاء", "Cancel"); }
    public static String notifWhy() {
        return t("اسمح بالإشعارات عشان يوريك تقدم التفليش وانت برا التطبيق.",
                 "Allow notifications to see flashing progress outside the app.");
    }
    public static String resumeBtn() {
        return t("▶️ استئناف من حيث توقف", "▶️ Resume where it stopped");
    }
    public static String resumeHint(long bytes) {
        return t("توقف عند " + bytes + " بايت؛ الاستئناف يكمل من هناك.",
                 "Stopped at " + bytes + " bytes; resume continues there.");
    }
    public static String helpBtn() { return t("❓ شرح بسيط", "❓ Simple guide"); }
    public static String restoreBtn() { return t("🧹 استرجاع الفلاشة", "🧹 Restore drive"); }
    public static String confirmTitle() { return t("⚠️ سيُمسح كل شيء على الفلاشة", "⚠️ Everything on the drive will be erased"); }
    public static String confirmYes() { return t("نعم، امسح وفلّش", "Yes, erase & flash"); }
    public static String confirmFormatYes() { return t("نعم، امسح وهيّئ", "Yes, erase & format"); }
    public static String phase(String key) {
        if (key.equals("write")) return t("جارٍ الكتابة…", "Writing…");
        if (key.equals("resume")) return t("جارٍ الاستئناف…", "Resuming…");
        if (key.equals("multi")) return t("جارٍ تجهيز متعدد الأنظمة…", "Building multi-boot…");
        if (key.equals("interrupted")) return t("توقف العمل السابق", "Previous run stopped");
        if (key.equals("verify")) return t("جارٍ التحقق…", "Verifying…");
        if (key.equals("hash")) return t("جارٍ حساب SHA-256…", "Hashing SHA-256…");
        if (key.equals("format")) return t("جارٍ التهيئة…", "Formatting…");
        if (key.equals("badblocks")) return t("جارٍ فحص القطاعات التالفة (قراءة)…", "Checking bad blocks (read)…");
        if (key.equals("fullformat")) return t("جارٍ التهيئة الكاملة (تصفير)…", "Full format (zeroing)…");
        if (key.equals("warn-no-efi")) return t("تنبيه: لا يوجد ملف إقلاع EFI في الصورة", "Warning: no EFI boot file in image");
        return key;
    }
    public static String doneOk() { return t("✅ تم بنجاح! الفلاشة جاهزة للإقلاع", "✅ Done! The drive is ready to boot"); }
    public static String doneFormat() { return t("✅ تمت التهيئة، الفلاشة رجعت تخزينًا عاديًا", "✅ Formatted, drive is plain storage again"); }
    public static String failed() { return t("❌ فشل: ", "❌ Failed: "); }
    public static String cancelled() { return t("أُلغي العمل", "Cancelled"); }
    public static String speed() { return t("السرعة", "Speed"); }
    public static String remaining() { return t("المتبقي", "Left"); }
    public static String capacity() { return t("السعة", "Capacity"); }
    public static String size() { return t("الحجم", "Size"); }
    public static String type() { return t("النوع", "Type"); }
    public static String compressed() { return t("مضغوط، يُفك تلقائيًا", "compressed, auto-unpacked"); }
    public static String back() { return t("‹ رجوع", "‹ Back"); }
    public static String chooseFs() { return t("اختر نظام الملفات للتهيئة", "Choose file system to format"); }
    public static String fat32Desc() {
        return t("FAT32 — يعمل على كل الأنظمة، حد الملف 4GB",
                 "FAT32 — works everywhere, 4GB file limit");
    }
    public static String exfatDesc() {
        return t("exFAT — للملفات الكبيرة، ويندوز وماك ولينكس حديث",
                 "exFAT — big files, Windows/Mac/modern Linux");
    }
    public static String needFileDrive() {
        return t("اختر ملفًا ووصّل فلاشة أولًا", "Pick a file and plug a drive first");
    }
    public static String tooBig() { return t("الملف أكبر من الفلاشة", "File is larger than the drive"); }
    public static String hashIs() { return t("بصمة SHA-256:", "SHA-256:"); }
    public static String langBtn() { return ar ? "EN" : "عربي"; }
    public static String singleMode() { return t("نظام واحد", "Single OS"); }
    public static String multiMode() { return t("🗂️ متعدد الأنظمة", "🗂️ Multi-boot"); }
    public static String addSystems() { return t("➕ إضافة أنظمة ISO/IMG", "➕ Add ISO/IMG systems"); }
    public static String addOneMore() { return t("＋ إضافة نظام آخر", "＋ Add another system"); }
    public static String scanExisting() { return t("🔍 فحص الفلاشة: أنظمة موجودة؟", "🔍 Scan drive: existing systems?"); }
    public static String existingTitle() { return t("🗂️ أنظمة موجودة على الفلاشة (Ventoy)", "🗂️ Systems already on the drive (Ventoy)"); }
    public static String notVentoy() {
        return t("ليست Ventoy بعد؛ أول مرة تُمسح، وبعدها إضافة بدون مسح.",
                 "Not Ventoy yet; first run erases, later adds keep data.");
    }
    public static String freeSpace(String free) { return t("المساحة الحرة: " + free, "Free space: " + free); }
    public static String addNoErase() { return t("➕ إضافة للفلاشة الحالية بدون مسح", "➕ Add to current drive, no erase"); }
    public static String confirmAddTitle() { return t("إضافة بدون مسح ✅", "Add without erasing ✅"); }
    public static String confirmAddYes() { return t("نعم، أضف بدون مسح", "Yes, add, keep existing"); }
    public static String deleteExistingTitle() { return t("حذف نظام موجود؟", "Delete existing system?"); }
    public static String deleteYes() { return t("نعم، احذف", "Yes, delete"); }
    public static String multiHint() {
        return t("أضف أي عدد بزر ＋، وإعدادات كل نظام ببطاقته.",
                 "Add any number with ＋; each system has its own card settings.");
    }
    public static String driveVsSystem() {
        return t("💾 الفلاشة: إعداد مرة وحدة للكل\n💿 كل نظام: إعداداته داخل بطاقته",
                 "💾 Drive: set once for all\n💿 Each system: settings in its card");
    }
    public static String driveSettings() {
        return t("⚙️ إعدادات الفلاشة — التقسيم والإقلاع العام",
                 "⚙️ Drive settings — partitioning & overall boot");
    }
    public static String systemSettings() {
        return t("⚙️ إعدادات هذا النظام", "⚙️ This system's settings");
    }
    public static String noEncrypt() { return t("بدون تشفير", "no encryption"); }
    public static String persistenceFor(String gb) {
        return t("مساحة الحفظ: " + gb + " GB", "Persistence: " + gb + " GB");
    }
    public static String smartDistribute() { return t("✨ توزيع ذكي", "✨ Smart distribute"); }
    public static String startMulti() { return t("⚡ ابدأ المتعدد", "⚡ Start multi-boot"); }
    public static String totalOf(String used, String cap) {
        return t("المجموع " + used + " من " + cap, "Total " + used + " of " + cap);
    }
    public static String encryptPersistence() {
        return t("🔐 تشفير حفظ هذا النظام برقم سري خاص", "🔐 Encrypt this system's persistence with its own PIN");
    }
    public static String pinLock() { return t("🔐 قفل الرقم السري", "🔐 PIN lock"); }
    public static String enterPin() { return t("أدخل الرقم السري", "Enter PIN"); }
    public static String createPin() { return t("اختر رقمًا سريًا", "Choose a PIN"); }
    public static String confirmPin() { return t("أكّد الرقم السري", "Confirm PIN"); }
    public static String pinWarn() {
        return t("⚠️ نسيان الرقم = فقدان البيانات المشفرة.",
                 "⚠️ Forgetting the PIN loses encrypted data.");
    }
    public static String wrongPin() { return t("رقم خاطئ، حاول مجددًا", "Wrong PIN, try again"); }
    public static String pinSet() { return t("تم تفعيل القفل ✅", "PIN lock enabled ✅"); }
    public static String pinOff() { return t("إيقاف القفل", "Disable lock"); }
    public static String decryptFile() { return t("🔓 فك تشفير ملف حفظ", "🔓 Decrypt persistence file"); }

    // Rufus-order sections (1.5.0)
    public static String driveProps() { return t("خصائص الفلاشة", "Drive Properties"); }
    public static String device() { return t("الفلاشة / الجهاز", "Device"); }
    public static String bootSelection() { return t("اختيار الإقلاع / الملف", "Boot selection"); }
    public static String persistSize() { return t("حجم قسم الحفظ", "Persistent partition size"); }
    public static String noPersistence() { return t("0 (بدون حفظ)", "0 (No persistence)"); }
    public static String persistSingleNote() {
        return t("الحفظ المضمون: Ubuntu وDebian/Kodachi فقط.",
                 "Assured persistence: Ubuntu & Debian/Kodachi only.");
    }
    public static String targetSystem() { return t("نظام الهدف", "Target system"); }
    public static String advDriveProps() { return t("خصائص متقدمة للفلاشة", "Advanced drive properties"); }
    public static String advFormatOpts() { return t("خيارات تهيئة متقدمة", "Advanced format options"); }
    public static String showSection(String name) { return t("إظهار " + name, "Show " + name); }
    public static String hideSection(String name) { return t("إخفاء " + name, "Hide " + name); }
    public static String formatOptions() { return t("خيارات التهيئة", "Format Options"); }
    public static String volumeLabel() { return t("اسم الفلاشة", "Volume label"); }
    public static String volumeLabelMultiNote() {
        return t("بالمتعدد يبقى الاسم Ventoy.", "In multi mode the label stays Ventoy.");
    }
    public static String clusterSize() { return t("حجم العنقود Cluster", "Cluster size"); }
    public static String clusterAuto() { return t("تلقائي (افتراضي)", "Auto (Default)"); }
    public static String quickFormat() { return t("تهيئة سريعة", "Quick format"); }
    public static String quickFormatNote() {
        return t("إلغاؤها = تصفير كامل، بطيء جدًا.", "Off = full zeroing, very slow.");
    }
    public static String badBlocks() { return t("فحص القطاعات التالفة (قراءة، مرة وحدة)", "Check bad blocks (read, 1 pass)"); }
    public static String badBlocksNote() {
        return t("قراءة كاملة قبل البدء؛ قد يطول على 256GB.",
                 "Full read scan first; may take long on 256GB.");
    }
    public static String status() { return t("الحالة", "Status"); }
    public static String ready() { return t("جاهز", "READY"); }
    public static String close() { return t("إغلاق", "CLOSE"); }
    public static String start() { return t("ابدأ", "START"); }
    public static String systemsSection() { return t("الأنظمة", "Systems"); }
    public static String advDriveNote() {
        return t("فلاشات وقارئات SD فقط، لا هاردات/SSD.",
                 "Flash/SD readers only, no HDD/SSD.");
    }

    public static String helpTitle() { return t("شرح بسيط", "Simple guide"); }
    public static String helpBody() {
        if (ar) return
            "وش يسوي التطبيق؟\n"
            + "يحوّل فلاشتك العادية إلى فلاشة إقلاع تثبّت منها نظام تشغيل (لينكس، ويندوز…) على أي كمبيوتر، وكل الشغل من جوالك بدون روت وبدون كمبيوتر.\n\n"
            + "متى تحتاجه؟\n"
            + "إذا خرب نظام كمبيوترك، أو تبي تجرّب لينكس مثل Kodachi وUbuntu، أو تثبّت ويندوز من جديد، وما عندك كمبيوتر ثاني يجهّز الفلاشة.\n\n"
            + "كيف يشتغل؟ ٣ خطوات بس:\n"
            + "١) اختر ملف النظام (ISO أو IMG، وحتى لو مضغوط ZIP/GZ/XZ يفكّه بنفسه).\n"
            + "٢) وصّل الفلاشة بجوالك (USB-C مباشرة أو محوّل OTG) ووافق على الوصول.\n"
            + "٣) اضغط «ابدأ التفليش» وأكّد المسح. العدّاد يوريك التقدم والسرعة والوقت المتبقي.\n\n"
            + "الإعدادات التلقائية حسب ماذا؟\n"
            + "التطبيق يقرأ نوع ملفك ويضبط نفسه: لينكس وصور IMG تُكتب مباشرة Raw فتقلع UEFI وBIOS، وويندوز يُنسخ على FAT32 ليقلع UEFI لأن الكتابة المباشرة لا تُقلعه. تقدر تعدّل من «إعدادات متقدمة» الظاهرة دائمًا تحت الملف (الوضع، تقسيم MBR/GPT، FAT32/exFAT، إقلاع BIOS/UEFI) إذا حبيت، والتطبيق ما يرفض.\n\n"
            + "أي خيار يناسبك؟\n"
            + "• تجربة/تثبيت لينكس: خلّ كل شيء تلقائيًا.\n"
            + "• تثبيت ويندوز: تلقائي بعد، بس تأكد أن كمبيوترك UEFI (أغلب الحديث).\n"
            + "• يُقسّم install.wim الكبير تلقائيًا على FAT32 للصيغ المدعومة. يمكنك أيضًا استخدام أجزاء SWM جاهزة.\n"
            + "• ماك DMG: أغلبها مضغوط بصيغة الماك ولا تُفلش مباشرة؛ حوّلها IMG خام أولًا.\n"
            + "• بعد ما تخلص: زر «استرجاع الفلاشة» يرجعها تخزينًا عاديًا FAT32 أو exFAT.\n\n"
            + "تنبيهات مهمة:\n"
            + "• التفليش يمسح الفلاشة كاملة، انقل ملفاتك منها أولًا.\n"
            + "• لا تفصل الفلاشة أثناء الكتابة. تقدر تطلع من التطبيق أو تشغّل غيره فوقه والتفليش يكمل بالخلفية بإشعار ثابت، والشاشة تبقى شغالة أثناء التفليش فقط.\n"
            + "• الفلاشة لازم تكون أكبر من ملف النظام.\n"
            + "• الهاردات والـSSD عبر USB غير مدعومة؛ فلاشات وقارئات SD فقط.\n\n"
            + "متعدد الأنظمة:\n"
            + "من زر «متعدد الأنظمة» اختر عدة ISO/IMG، وخصّص كل نظام داخل بطاقته: إقلاعه UEFI/BIOS ومساحة حفظه وتشفيره برقمه الخاص 4 أو 6 أرقام (أو التوزيع الذكي للحفظ)، وإعدادات الفلاشة العامة MBR/GPT وFAT32/exFAT وإقلاعها تُضبط مرة وحدة للكل، ويظهر تحذير على بطاقة أي نظام يتعارض معها، فتُهيأ الفلاشة بقسم exFAT للصور وقسم إقلاع Ventoy (مفتوح المصدر GPL-3.0) وتظهر قائمة اختيار عند الإقلاع UEFI وBIOS. الحفظ يعمل لعائلتي أوبونتو (casper-rw) وديبيان/كوداتشي (persistence)؛ غيرها قد لا يحفظ. تشفير الحفظ برقم سري يحمي الملف لكنه لا يعمل عند الإقلاع حتى تفكّه من التطبيق.\n\n"
            + "الأنظمة المدعومة (بروفايلات إعدادات جاهزة، لا تعريفات عتاد):\n"
            + "لينكس: أوبونتو وعائلتها، ديبيان، كوداتشي، كالي، تيلز، منت، بوب، آرتش، مانجارو، فيدورا، سوزي، سنت/روكي/ألما وغيرها. ويندوز 10/11 UEFI. ماك IMG الخام. BSD: فري/أوبن/نت، بروكسموكس، ترو ناس، أوبن سنس. إنقاذ وأدوات: GParted، كلونزيلا، ميم تست، هيرنز، فري دوس. راسبيري وARM، كروم أو إس، أندرويد x86.\n\n"
            + "القفل والتشفير:\n"
            + "رقم سري 4 أو 6 أرقام يقفل فتح التطبيق، وتشفير الحفظ AES-256-GCM بمفتاح PBKDF2 من رقمك. نسيان الرقم = فقدان البيانات المشفرة.\n\n"
            + "صورة ISOHybrid: يظهر اختيار وضع الكتابة بعد اختيار الملف — DD صورة قرص خام (التوصية للإقلاع UEFI+BIOS المضمون، بدون قسم حفظ) أو ISO نسخ ملفات ظاهرة مع قسم حفظ ext2 عند اختيار حجم (إقلاع UEFI). الاختيار يُحفظ.\n\n"
            + "ترتيب الشاشة مثل Rufus: خصائص الفلاشة (الجهاز، اختيار الإقلاع، حجم الحفظ، مخطط التقسيم بجانب نظام الهدف، خصائص متقدمة قابلة للطي)، ثم خيارات التهيئة (اسم الفلاشة، نظام الملفات بجانب حجم العنقود، خيارات متقدمة: تهيئة سريعة/كاملة وفحص قطاعات تالفة بالقراءة)، ثم الحالة وزرا البدء والإغلاق. في المتعدد تأتي بطاقات الأنظمة بعد إعدادات الفلاشة وقبل الحالة.";
        return
            "What does this app do?\n"
            + "It turns a plain USB drive into a bootable installer for an operating system (Linux, Windows…) on any computer — all from your phone, no root, no PC.\n\n"
            + "When do you need it?\n"
            + "When a computer's system breaks, you want to try Linux like Kodachi or Ubuntu, or reinstall Windows, and no second computer is around to prepare the drive.\n\n"
            + "How it works — just 3 steps:\n"
            + "1) Pick the OS file (ISO or IMG; even ZIP/GZ/XZ compressed, it unpacks itself).\n"
            + "2) Plug the drive into your phone (direct USB-C or OTG adapter) and allow access.\n"
            + "3) Tap “Start flashing” and confirm the erase. The gauge shows progress, speed and time left.\n\n"
            + "Auto settings — based on what?\n"
            + "The app reads your file type and configures itself: Linux and IMG images are raw-written (UEFI+BIOS boot), Windows is copied onto FAT32 for UEFI boot because raw write cannot boot it. You can override anything under the always-visible “Advanced” settings (mode, MBR/GPT, FAT32/exFAT, BIOS/UEFI); the app never refuses.\n\n"
            + "Which option fits you?\n"
            + "• Try/install Linux: leave everything on Auto.\n"
            + "• Install Windows: Auto too, just make sure the PC is UEFI (most modern ones).\n"
            + "• Supported large install.wim files split automatically on FAT32. Pre-split SWM sets are also supported.\n"
            + "• macOS DMG: mostly Apple-compressed and not directly flashable; convert to raw IMG first.\n"
            + "• Afterwards: “Restore drive” turns it back into plain FAT32/exFAT storage.\n\n"
            + "Important:\n"
            + "• Flashing erases the whole drive — copy your files off first.\n"
            + "• Never unplug during writing. You can leave the app or use another app over it; flashing continues in the background with a fixed notification, and the screen stays on only while flashing.\n"
            + "• The drive must be bigger than the OS file.\n"
            + "• USB hard drives/SSDs are not supported; flash drives and SD readers only.\n\n"
            + "Multi-boot: pick several ISO/IMG files and customize each system in its card — its UEFI/BIOS boot, persistence GB and encryption with its own 4/6-digit PIN (or Smart distribute); drive-wide MBR/GPT, FAT32/exFAT and boot are set once for all, with a warning on any conflicting card; the drive gets an exFAT data partition plus a Ventoy boot partition (open source, GPL-3.0) with a boot menu on UEFI and BIOS. Persistence works for Ubuntu family (casper-rw) and Debian/Kodachi family (persistence). Encrypted persistence is protected but cannot boot until decrypted in the app.\n\n"
            + "Supported systems (ready setting profiles, no hardware drivers): Linux distros, Windows 10/11 UEFI, raw macOS IMG, BSD/Proxmox/TrueNAS/OPNsense, rescue tools, Raspberry Pi/ARM, ChromeOS, Android-x86.\n\n"
            + "PIN lock (4 or 6 digits) locks the app; persistence encryption is AES-256-GCM with a PBKDF2 key from your PIN. Forgetting it loses the encrypted data.\n\n"
            + "ISOHybrid image: a write-mode choice appears after boot selection — DD raw disk image (recommended for guaranteed UEFI+BIOS boot, no persistence) or ISO visible file copy with an ext2 persistence partition when a size is set (UEFI boot). The choice is saved.\n\n"
            + "Screen order follows Rufus: Drive Properties (device, boot selection, persistence size, partition scheme beside target system, collapsible advanced drive properties), then Format Options (volume label, file system beside cluster size, advanced options: quick/full format and read-only bad-block check), then Status with Start/Close. In multi mode, system cards come after drive settings and before Status.";
    }
}
