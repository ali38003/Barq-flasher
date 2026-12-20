# ⚡ BARQ - Flasher & info

**English** · [العربية](#العربية)

BARQ - Flasher & info is an Arabic-first Android app (with one-tap English) that writes
bootable operating-system images to a USB flash drive directly from your phone —
**no root and no computer required**. It talks to the drive through the Android
USB Host API and a from-spec SCSI Mass Storage (BOT) implementation.

## Features

- **Single-system mode** with a Rufus-style layout: Drive Properties → Format
  Options → Status.
  - Linux ISOs (Ubuntu, Debian/Kodachi, Arch, Fedora…): raw write, UEFI + BIOS.
  - ISOHybrid choice: **ISO mode** (file copy, visible files, persistence
    partition) or **DD mode** (raw sector-by-sector).
  - Official Windows 10/11 ISO: UEFI mode (FAT32/exFAT file copy).
  - Raw IMG images (Raspberry Pi, ChromeOS, raw Mac IMG…).
  - Compressed images decompressed on the fly: ZIP, GZ, XZ, BZ2, LZ4, TAR.
  - Auto-detection of image type and suggested settings, with full manual
    override: write mode, MBR/GPT, FAT32/exFAT, UEFI/BIOS, cluster size,
    volume label, quick/full format, bad-block read check, verify, SHA-256.
- **Multi-system mode (Ventoy)**: put any number of systems on one stick with
  the **＋ Add another system** button. Each system has its own settings card:
  boot mode, persistence size (slider), and optional PIN encryption
  (4 or 6 digits, digits only).
- **Add without erasing**: scan an existing Ventoy stick and add new systems
  to its free space, or delete an existing system — existing systems stay.
- **Smart, resilient writing**: per-command timing, adaptive chunk size and
  pacing for slow sticks, cache syncs, automatic recovery from stalls, and a
  **resume** button that continues from the last completed chunk.
- **Background operation**: flashing continues in a foreground service with a
  live progress notification, even if you open another app. The screen/system
  stay awake only while flashing, then return to your phone's normal settings.
- **Safety**: erase confirmation with stick name and capacity, optional
  SHA-256 before, automatic read-back verification after, restore-to-storage
  (FAT32/exFAT) when you are done.
- **App lock**: optional 4/6-digit PIN. Persistence encryption uses
  AES-256-GCM with a PBKDF2-derived key; the PIN itself is never stored.
- Purple-on-black visual UI with gauges and bars, Arabic RTL + English.

## Requirements

- Android 8.0+ (minSdk 26), USB Host (OTG) support.
- A USB flash drive or SD-card reader (USB-C direct or OTG adapter).
- To build: JDK 17 and Android SDK (build-tools, platform android-34).

## Building

```bash
export JAVA_HOME=/path/to/jdk17
export ANDROID_SDK=/path/to/android-sdk
./build.sh
```

The script compiles resources and Java, dexes, aligns, and signs with a
locally generated debug keystore (`debug.keystore`, created on first build —
never commit it). The APK is written to `out/barq-flasher.apk`.

> **Binary assets are not in this repository.** Before building, place:
> - `libs/commons-compress.jar` (Apache Commons Compress 1.21, Apache-2.0) and
>   `libs/xz.jar` (XZ for Java, public domain).
> - Ventoy 1.1.19 boot files in `assets/ventoy/`: `boot.img`, `core.img.xz`,
>   `ventoy.disk.img.xz` (see `assets/ventoy/NOTICE.txt`).
> - Launcher icons in `res/mipmap-*/ic_launcher*.png` and
>   `res/drawable/ic_stat.png`.

## Usage

1. Install the APK (allow installs from this source; if Play Protect warns,
   choose “More details → Install anyway”).
2. Pick a system image (ISO/IMG, compressed is fine) — or switch to
   multi-system mode and add as many as you like.
3. Connect the flash drive, approve USB access, review the detected settings
   (adjust anything manually), then press **Start** and confirm the erase.
4. Boot your computer from the stick (usually F12 boot menu → UEFI USB).

## Honest limitations

- Windows boots **UEFI only** here; legacy BIOS Windows boot is not guaranteed.
  Standard non-solid MSWIM 1.13 sources/install.wim files over the FAT32 limit are split into SWM parts. Use the optional FAT32 + NTFS mode for a single large Windows install.wim or install.esd file.
- Persistence is practically assured only for the **Ubuntu family**
  (`casper-rw`) and **Debian/Kodachi family** (`persistence.conf`).
- **Encrypted persistence does not boot directly** — decrypt it in the app
  first. Forgetting the PIN means losing that data.
- Compressed DMG cannot be flashed directly; convert to raw IMG first.
  7z and Zstandard must be extracted first.
- Flash drives and SD readers only; USB HDDs/SSDs are not supported.
- GPT multi-boot is UEFI-only; FAT32 multi-boot limits files/persistence to
  4 GB, and later add-without-erase needs exFAT.
- Flashing erases the target stick. Double-check the name and capacity in the
  confirmation dialog.

## License / third-party notice

Multi-boot mode embeds unmodified boot files from **Ventoy 1.1.19**, which is
free software licensed under the **GNU GPL v3.0**
(source: https://github.com/ventoy/Ventoy). See `assets/ventoy/NOTICE.txt`.
Decompression libraries: XZ for Java (public domain) and Apache Commons
Compress (Apache-2.0). Everything runs on-device; no servers, no tracking.

---

<a id="العربية"></a>

# ⚡ BARQ - Flasher & info

تطبيق أندرويد عربي أولًا (مع إنجليزي بزر واحد) يفلش أنظمة التشغيل على
فلاشة USB من الجوال مباشرة، **بدون روت وبدون كمبيوتر**. يتواصل مع
الفلاشة عبر USB Host وبروتوكول SCSI Mass Storage مكتوب من المواصفات.

## الميزات

- **وضع النظام الواحد** بترتيب Rufus: خصائص الفلاشة ← خيارات التهيئة ← الحالة.
  - لينكس (Ubuntu وDebian/Kodachi وArch وFedora…): كتابة خام، إقلاع UEFI+BIOS.
  - خيار ISOHybrid: **وضع ISO** (نسخ ملفات + قسم حفظ) أو **وضع DD** (خام).
  - ويندوز 10/11 الرسمي: وضع UEFI بنسخ الملفات على FAT32/exFAT.
  - صور IMG الخام (راسبيري باي، ChromeOS، ماك IMG خام…).
  - مضغوطات تُفك أثناء الكتابة: ZIP وGZ وXZ وBZ2 وLZ4 وTAR.
  - كشف تلقائي لنوع الملف والإعدادات المقترحة، مع تعديل يدوي كامل:
    الوضع، MBR/GPT، FAT32/exFAT، UEFI/BIOS، حجم العنقود، اسم الفلاشة،
    تهيئة سريعة/كاملة، فحص القطاعات التالفة، التحقق، SHA-256.
- **وضع متعدد الأنظمة (Ventoy)**: أي عدد من الأنظمة على فلاشة وحدة بزر
  **＋ إضافة نظام آخر**، ولكل نظام بطاقة إعدادات لوحده: إقلاعه، مساحة
  حفظه بمنزلق، وتشفير اختياري برقم سري 4 أو 6 أرقام (أرقام فقط).
- **إضافة بدون مسح**: فحص فلاشة Ventoy موجودة وإضافة أنظمة جديدة على
  المساحة الحرة، أو حذف نظام موجود، والباقي يبقى.
- **كتابة ذكية وصبورة**: قياس زمن كل أمر، تكييف الحجم والإيقاع مع
  الفلاشات البطيئة، مزامنة كاش، استرداد تلقائي من التعليق، وزر
  **استئناف** يكمل من آخر جزء مكتمل.
- **عمل بالخلفية**: التفليش يكمل بخدمة أمامية وإشعار تقدم ثابت حتى لو
  فتحت برنامجًا ثانيًا، والشاشة/النظام يبقيان شغالين أثناء التفليش فقط
  ثم يرجعان لإعدادات جوالك الطبيعية.
- **أمان**: تأكيد مسح باسم الفلاشة وسعتها، SHA-256 اختياري قبل، تحقق
  تلقائي بعد، واسترجاع الفلاشة تخزينًا عاديًا FAT32/exFAT بعد ما تخلص.
- **قفل التطبيق** برقم سري 4/6 اختياري، وتشفير الحفظ بـAES-256-GCM
  ومفتاح PBKDF2، والرقم نفسه لا يُحفظ أبدًا.
- واجهة بنفسجية على أسود بعدّادات وأشرطة، عربي RTL + إنجليزي.

## المتطلبات

- أندرويد 8.0+ (minSdk 26) ودعم USB Host (OTG).
- فلاشة USB أو قارئ SD (Type-C مباشرة أو محوّل OTG).
- للبناء: JDK 17 وAndroid SDK (build-tools ومنصة android-34).

## البناء

```bash
export JAVA_HOME=/path/to/jdk17
export ANDROID_SDK=/path/to/android-sdk
./build.sh
```

السكربت يبني ويوقّع بمفتاح تصحيح محلي (`debug.keystore` يُنشأ أول بناء —
لا ترفعه أبدًا)، ويكتب الـAPK في `out/barq-flasher.apk`.

> **الملفات الثنائية ليست في هذا المستودع.** قبل البناء ضع:
> - `libs/commons-compress.jar` و`libs/xz.jar`.
> - ملفات إقلاع Ventoy 1.1.19 في `assets/ventoy/` (انظر NOTICE.txt).
> - أيقونات التشغيل في `res/mipmap-*/` و`res/drawable/ic_stat.png`.

## الاستخدام

1. ثبّت الـAPK واسمح بالتثبيت من هذا المصدر.
2. اختر ملف النظام، أو ادخل وضع متعدد الأنظمة وأضف ما تريد.
3. وصّل الفلاشة ووافق على إذن USB، راجع الإعدادات وعدّل ما تريد،
   ثم **ابدأ** وأكّد المسح.
4. أقلع كمبيوترك من الفلاشة (غالبًا F12 ثم UEFI USB).

## حدود صريحة

- ويندوز يتطلب UEFI. يقسم برق ملف install.wim الكبير تلقائيًا عند النسخ إلى FAT32 للصور القياسية غير الصلبة MSWIM 1.13. يدعم قراءة UDF البصري ضمن القيود أدناه.
- الحفظ مضمون عمليًا لعائلتي **Ubuntu** و**Debian/Kodachi** فقط.
- **الحفظ المشفر لا يقلع مباشرة** — فك تشفيره من التطبيق أول، ونسيان
  الرقم يعني فقدان البيانات.
- DMG المضغوط لا يُفلش مباشرة، و7z وZstandard يُفكّان أولًا.
- فلاشات وقارئات SD فقط؛ الهاردات والـSSD عبر USB غير مدعومة.
- التفليش يمسح الفلاشة الهدف، تأكد من الاسم والسعة في نافذة التأكيد.

## الترخيص / ملاحظة الطرف الثالث

وضع متعدد الإقلاع يضمّن ملفات إقلاع **Ventoy 1.1.19** بدون تعديل، وهو
برنامج حر بترخيص **GNU GPL v3.0** (المصدر: https://github.com/ventoy/Ventoy).
انظر `assets/ventoy/NOTICE.txt`. كل شيء على الجهاز، لا خوادم ولا تتبع.

## Flash integrity and tests

Single-image RAW reads and hashes the decoded source before writing. Resume checks the device identifier, source digest and written prefix. Drives without serial numbers may require restarting after reconnect. Old checkpoints without this information are discarded. ISO extraction repeats the allocation and file reads on a discard-only device before writing. These checks add a read pass. With verification enabled the ISO path reads the actual files back and checks sizes and SHA-256, including generated SWM parts and patched configurations. Verification does not establish firmware bootability.

With the two jars described above under libs/ and a JDK 17 shell, run the following commands from the repository root. All tests below operate on simulated media.

~~~bash
set -e
mkdir -p build/tests
cp="libs/commons-compress.jar:libs/xz.jar"
javac --release 8 -encoding UTF-8 -cp "$cp" -d build/tests $(grep -L '^import android\.' src/com/ali/flasher/*.java) test/*.java
for t in com.ali.flasher.UdfTest com.ali.flasher.BootInspectorTest test.NtfsReaderTest com.ali.flasher.NtfsVolumeTest com.ali.flasher.NtfsSetupTest test.PartitionTest test.FlashSafetyTest test.SwmPreflightTest test.MultiSizeTest com.ali.flasher.IsoVerifierTest com.ali.flasher.IsoRoundTripTest com.ali.flasher.WimSplitTest
do
  java -cp "build/tests:$cp" "$t"
done
~~~

## Optical images, NTFS and EFI

- Selecting an uncompressed image reads the UDF tree in preference to an ISO9660 bridge. Tested with 2048-byte optical UDF 1.02 and 2.01, one physical type-1 partition and the anchor at sector 256. Virtual maps, metadata partitions and sparse files are unsupported.
- Image details report the local PE/COFF and Authenticode result for exposed EFI files under EFI/ and bootmgr.efi. The primary embedded SHA-256/RSA signature is checked against its signer and image digest. Device trust stores, timestamps, nested signatures and revocation lists are outside this check. Unsupported or malformed files are counted as inconclusive. An explicit digest or RSA mismatch stops file extraction. Raw disk writes are not gated by this check. Inspection is bounded to 128 loaders, 32 MiB each and 128 MiB overall.
- At the final Windows confirmation select FAT32 + NTFS for an EFI image containing sources/boot.wim and exactly one sources/install.wim or sources/install.esd. The first partition holds boot files. The second holds the install image. The separate restore workflow can create a blank NTFS data volume. These modes use 512-byte sectors, a 128 MiB to 1 TiB NTFS partition, 4 KiB clusters and no Linux persistence. This is a dedicated formatter and Windows media path. General editing of existing NTFS filesystems is outside its scope.
- The Java tests use simulated drives. The optional host test below uses a large file in a fresh directory under the specified output folder and preserves it for independent inspection. Allow at least 6 GiB free. See [template generation and license](tools/NTFS_TEMPLATES.md).

~~~bash
mkdir -p build/fixtures
java -cp "build/tests:$cp" com.ali.flasher.NtfsVolumeTest build/fixtures --large
~~~

### طريقة الاستخدام

عند اختيار صورة غير مضغوطة تظهر نتيجة قراءة UDF أو ISO9660 وفحص محمّلات EFI الظاهرة. التحقق محلي لتوقيع SHA-256 مع RSA ولا يفحص ثقة الجهاز أو الإلغاء. عند التأكيد الأخير لويندوز اختر FAT32 + NTFS لتخصيص قسم للإقلاع وآخر لملف التثبيت. خيار NTFS المنفرد متاح عند استعادة الفلاشة للتخزين. كلا المسارين يمسحان محتوى الفلاشة بعد التأكيد. لا تشمل الاختبارات الحالية إقلاع جهاز فعلي أو تثبيت ويندوز.
