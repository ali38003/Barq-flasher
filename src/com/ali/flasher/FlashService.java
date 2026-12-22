package com.ali.flasher;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.net.Uri;
import android.os.IBinder;
import android.os.PowerManager;

import java.io.InputStream;

/** Foreground service running the flash job so it survives backgrounding. */
public class FlashService extends Service {
    public static class Job {
        public UsbDevice device;
        long expectedCapacity;
        String resumeDrive;
        public Uri uri;
        public String fileName;
        public long fileSize;
        public FlashEngine.Options options = new FlashEngine.Options();
        public boolean hashFirst;
        public boolean formatOnly;
        public long resumeBytes;
        public java.util.List<MultiEngine.Item> multiItems; // non-null = multi-boot
        public MultiEngine.Options multiOptions = new MultiEngine.Options();
        public boolean checkBadBlocks;  // read-scan whole drive before starting
        public boolean addToExisting;   // add multiItems to existing Ventoy, no erase
        public String deleteExistingImage; // non-null = delete this image from Ventoy
    }

    public static class State {
        public boolean running;
        public boolean finished;
        public String error;
        public String phase = "";
        public long done, total = -1;
        public double speedBps;
        public long etaSec = -1;
        public String hash;
        public boolean formatOnly;
        public boolean canResume;
        public String currentFile = "";
        public long resumeBytes;
        public long writeDone;
    }

    public interface Listener { void onState(State s); }

    public static Job pendingJob;
    public static Job lastJob;
    public static final State state = new State();
    public static Listener listener;
    private static volatile boolean cancelFlag;

    public static void cancel() { cancelFlag = true; }

    private PowerManager.WakeLock wakeLock;
    private Thread worker;
    private long lastTime, lastDone, lastPersist, lastNotify;
    private int lastNotifyPct = -1;
    private String lastPhase = "";

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        final Job job = pendingJob;
        if (job == null) {
            // Restart/redelivery with no job: never kill a running flash.
            if (worker == null || !worker.isAlive()) stopSelf();
            return START_NOT_STICKY;
        }
        if (worker != null && worker.isAlive()) {
            // One flash at a time; a duplicate start must not disturb it.
            return START_NOT_STICKY;
        }
        pendingJob = null;
        cancelFlag = false;
        synchronized (state) {
            state.running = true;
            state.finished = false;
            state.error = null;
            state.phase = "write";
            state.done = 0;
            state.total = -1;
            state.speedBps = 0;
            state.etaSec = -1;
            state.hash = null;
            state.formatOnly = job.formatOnly;
            state.canResume = false;
            state.resumeBytes = job.resumeBytes;
            state.writeDone = job.resumeBytes;
            state.done = job.resumeBytes;
        }
        lastJob = job;
        createChannel();
        // Foreground service + ongoing progress notification: the job keeps
        // running if the user leaves the app or opens another app over it.
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(7, buildNotification(0, S.appName()),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            startForeground(7, buildNotification(0, S.appName()));
        }
        // CPU wake lock for the duration of the job only; released in
        // runJob's finally (done/cancel/error) and in onDestroy.
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ali-flasher:write");
        wakeLock.setReferenceCounted(false);
        wakeLock.acquire();
        worker = new Thread(new Runnable() {
            @Override public void run() { runJob(job); }
        }, "flash-worker");
        worker.start();
        return START_NOT_STICKY;
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        // Swiping the app away / closing its UI must not stop flashing:
        // the foreground service (stopWithTask=false) keeps the job alive.
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public void onDestroy() {
        // Only release here if no job is running; a running job releases
        // its own lock in runJob's finally when it actually stops.
        if ((worker == null || !worker.isAlive())
                && wakeLock != null && wakeLock.isHeld()) {
            wakeLock.release();
        }
        super.onDestroy();
    }

    private static String driveId(UsbDevice d, BlockIO io) throws Exception {
        String serial = null;
        try { serial = d.getSerialNumber(); } catch (SecurityException ignored) {}
        String key = d.getVendorId() + "/" + d.getProductId() + "/" + io.totalBlocks()
                + "/" + io.blockSize() + "/" + (serial == null || serial.isEmpty()
                ? "connection-" + d.getDeviceId() : "serial-" + serial);
        return FlashEngine.hex(java.security.MessageDigest.getInstance("SHA-256")
                .digest(key.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    }

    private void runJob(final Job job) {
        UsbMassStorage io = null;
        try {
            UsbManager mgr = (UsbManager) getSystemService(USB_SERVICE);
            io = UsbMassStorage.open(mgr, job.device);
            if (job.expectedCapacity > 0 && job.expectedCapacity != io.totalBlocks() * (long) io.blockSize())
                throw new java.io.IOException(S.t("تغيرت سعة الفلاشة", "Drive capacity changed"));
            if (!job.formatOnly && job.multiItems == null && job.deleteExistingImage == null
                    && Detector.MODE_RAW.equals(job.options.mode)) {
                String id = driveId(job.device, io);
                if (job.resumeBytes > 0 && !id.equals(job.resumeDrive))
                    throw new java.io.IOException(S.t("أعد توصيل الفلاشة الأصلية أو ابدأ من جديد",
                            "Reconnect the original drive or start a new write"));
                job.resumeDrive = id;
            }
            final Iso9660.Source src = new Iso9660.Source() {
                @Override public InputStream open() throws java.io.IOException {
                    InputStream in = getContentResolver().openInputStream(job.uri);
                    if (in == null) throw new java.io.IOException("cannot open file");
                    return in;
                }
                @Override public long size() { return job.fileSize; }
                @Override public String name() { return job.fileName; }
            };
            Progress prog = new Progress() {
                @Override public void onProgress(String phase, long done, long total) {
                    update(phase, done, total);
                }
                @Override public boolean isCancelled() { return cancelFlag; }
            };
            job.options.assets = new NtfsVolume.Assets() {
                public InputStream open(String path) throws java.io.IOException {
                    return getAssets().open(path);
                }
            };
            if (job.checkBadBlocks) checkBadBlocks(io, prog);
            if (job.formatOnly) {
                FlashEngine.format(io, job.options, prog);
            } else if (job.deleteExistingImage != null) {
                VentoyAdd.deleteSystem(io, job.deleteExistingImage, prog);
            } else if (job.multiItems != null && job.addToExisting) {
                VentoyAdd.addSystems(io, job.multiItems, prog);
            } else if (job.multiItems != null) {
                if (job.hashFirst && job.uri != null) {
                    String h = FlashEngine.sha256OfImage(src, prog);
                    synchronized (state) { state.hash = h; }
                    notifyListener();
                }
                MultiEngine.BootAssets assets = new MultiEngine.BootAssets();
                java.io.InputStream bootIn = getAssets().open("ventoy/boot.img");
                assets.bootImg = new byte[512];
                int got = 0;
                while (got < 512) {
                    int r = bootIn.read(assets.bootImg, got, 512 - got);
                    if (r < 0) break;
                    got += r;
                }
                bootIn.close();
                assets.coreImgXz = getAssets().open("ventoy/core.img.xz");
                assets.ventoyDiskImgXz = getAssets().open("ventoy/ventoy.disk.img.xz");
                MultiEngine.flashMulti(io, job.multiItems, assets, job.multiOptions, prog);
            } else {
                if (job.hashFirst && job.resumeBytes == 0 && !Detector.MODE_RAW.equals(job.options.mode)) {
                    String h = FlashEngine.sha256OfImage(src, prog);
                    synchronized (state) { state.hash = h; }
                    notifyListener();
                }
                if (Detector.MODE_WINDOWS.equals(job.options.mode)
                        || Detector.MODE_ISO.equals(job.options.mode)) {
                    FlashEngine.flashIsoFiles(io, src, job.options, prog);
                } else {
                    job.options.resumeFromBytes = job.resumeBytes;
                    FlashEngine.flashRaw(io, src, job.options, prog);
                    if (job.hashFirst) synchronized (state) { state.hash = job.options.resumeDigest; }
                }
            }
            synchronized (state) {
                state.running = false;
                state.finished = true;
                state.phase = "done";
                state.canResume = false;
                state.resumeBytes = 0;
            }
            clearResumePrefs(this);
            lastJob = null;
        } catch (Exception e) {
            boolean resumable;
            synchronized (state) {
                state.running = false;
                state.finished = true;
                state.error = "cancelled".equals(e.getMessage()) ? "cancelled"
                        : String.valueOf(e.getMessage());
                // Raw flashing can always resume from the last fully written
                // chunk, whatever interrupted it (stall, unplug, cancel).
                resumable = !job.formatOnly && job.multiItems == null
                        && Detector.MODE_RAW.equals(job.options.mode)
                        && state.writeDone > 0
                        && (job.resumeBytes > 0 || !"hash".equals(state.phase));
                state.canResume = resumable;
                state.resumeBytes = resumable ? state.writeDone : 0;
            }
            if (resumable) {
                job.resumeBytes = state.resumeBytes;
                lastJob = job;
                saveResumePrefs(this, job, state.resumeBytes);
            } else {
                clearResumePrefs(this);
            }
        } finally {
            if (io != null) io.close();
            if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
            notifyListener();
            stopForeground(true);
            showFinalNotification();
            stopSelf();
        }
    }

    /** Read-only bad-block scan (1 pass): every block must read back. */
    private void checkBadBlocks(BlockIO io, Progress prog) throws Exception {
        int bs = io.blockSize();
        long total = io.totalBlocks() * (long) bs;
        int chunk = 1024 * 1024;
        chunk -= chunk % bs;
        byte[] buf = new byte[chunk];
        long done = 0, lba = 0;
        while (done < total) {
            int want = (int) Math.min(chunk, total - done);
            int padded = want % bs == 0 ? want : want + bs - want % bs;
            try {
                io.read(lba, buf, 0, padded);
            } catch (Exception e) {
                throw new java.io.IOException(S.t(
                        "قطاع تالف عند " + done + " بايت: " + e.getMessage(),
                        "Bad block at byte " + done + ": " + e.getMessage()));
            }
            lba += padded / bs;
            done += want;
            if (prog.isCancelled()) throw new java.io.IOException("cancelled");
            prog.onProgress("badblocks", done, total);
        }
    }

    private void update(String phase, long done, long total) {
        long now = System.currentTimeMillis();
        synchronized (state) {
            if (!phase.equals(lastPhase)) {
                lastPhase = phase;
                lastTime = now;
                lastDone = done;
                state.speedBps = 0;
            } else if (now - lastTime >= 500) {
                double inst = (done - lastDone) * 1000.0 / (now - lastTime);
                state.speedBps = state.speedBps == 0 ? inst
                        : state.speedBps * 0.6 + inst * 0.4;
                lastTime = now;
                lastDone = done;
            }
            if (phase.startsWith("multi|")) {
                state.currentFile = phase.substring(6);
                phase = "multi";
            }
            state.phase = phase;
            state.done = done;
            state.total = total;
            if ("write".equals(phase)) state.writeDone = Math.max(state.writeDone, done);
            if ("verify".equals(phase) && total > 0) state.writeDone = total;
            state.etaSec = (total > done && state.speedBps > 0)
                    ? (long) ((total - done) / state.speedBps) : -1;
        }
        notifyListener();
        // Persist progress every few seconds so even if the app is killed
        // mid-write, reopening offers Resume from the last written chunk.
        if ("write".equals(phase) && lastJob != null
                && now - lastPersist > 5000 && state.writeDone > 0) {
            lastPersist = now;
            saveResumePrefs(this, lastJob, state.writeDone);
        }
        int pct = total > 0 ? (int) (done * 100 / total) : 0;
        // Throttle shade updates (percent change or once a second) so the
        // ongoing notification stays live without spamming the system.
        if (pct != lastNotifyPct || now - lastNotify >= 1000) {
            lastNotifyPct = pct;
            lastNotify = now;
            NotificationManager nm =
                    (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            nm.notify(7, buildNotification(pct, S.phase(phase) + " " + pct + "%"));
        }
    }

    private void notifyListener() {
        final Listener l = listener;
        if (l != null) {
            // Listener (Activity) posts to UI thread itself.
            l.onState(state);
        }
    }

    private void createChannel() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        NotificationChannel ch = new NotificationChannel("flash", S.appName(),
                NotificationManager.IMPORTANCE_LOW);
        nm.createNotificationChannel(ch);
    }

    private Notification buildNotification(int pct, String text) {
        Intent open = new Intent(this, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, "flash")
                .setContentTitle(S.appName())
                .setContentText(text)
                .setSmallIcon(R.drawable.ic_stat)
                .setContentIntent(pi)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setProgress(100, pct, pct == 0)
                .build();
    }

    private void showFinalNotification() {
        String text;
        synchronized (state) {
            if (state.error == null) text = state.formatOnly ? S.doneFormat() : S.doneOk();
            else if (state.canResume) text = S.resumeBtn() + " — " + S.failed() + state.error;
            else if (state.error.equals("cancelled")) text = S.cancelled();
            else text = S.failed() + state.error;
        }
        Intent open = new Intent(this, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification n = new Notification.Builder(this, "flash")
                .setContentTitle(S.appName())
                .setContentText(text)
                .setSmallIcon(R.drawable.ic_stat)
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build();
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        nm.notify(8, n);
    }

    private static void saveResumePrefs(Context ctx, Job job, long resumeBytes) {
        if (job == null || job.uri == null || resumeBytes <= 0 || job.formatOnly ||
                job.multiItems != null || !Detector.MODE_RAW.equals(job.options.mode)
                || job.resumeDrive == null || job.options.resumeDigest == null) return;
        SharedPreferences.Editor e =
                ctx.getSharedPreferences("flasher", MODE_PRIVATE).edit();
        e.putString("resume_drive", job.resumeDrive);
        e.putString("resume_digest", job.options.resumeDigest);
        e.putString("resume_uri", job.uri.toString());
        e.putString("resume_name", job.fileName);
        e.putLong("resume_size", job.fileSize);
        e.putLong("resume_bytes", resumeBytes);
        e.putString("resume_mode", job.options.mode);
        e.putBoolean("resume_verify", job.options.verify);
        e.putBoolean("resume_gpt", job.options.gpt);
        e.putString("resume_fs", job.options.fs);
        e.putString("resume_scheme", job.options.scheme);
        e.putString("resume_target", job.options.target);
        e.apply();
    }

    public static void clearResumePrefs(Context ctx) {
        ctx.getSharedPreferences("flasher", MODE_PRIVATE).edit()
                .remove("resume_drive").remove("resume_digest").remove("resume_uri").remove("resume_name").remove("resume_size")
                .remove("resume_bytes").remove("resume_mode").remove("resume_verify")
                .remove("resume_gpt").remove("resume_fs")
                .remove("resume_scheme").remove("resume_target").apply();
    }

    public static void clearResume(Context ctx) {
        synchronized (state) {
            state.canResume = false;
            state.resumeBytes = 0;
        }
        lastJob = null;
        clearResumePrefs(ctx);
    }

    /** On app reopen, restore a resumable job saved before a kill/crash.
     *  Never crash startup on corrupt/wrong-typed saved values. */
    public static void restoreResumeState(Context ctx) {
        synchronized (state) {
            if (state.running || state.canResume) return;
        }
        try {
            SharedPreferences p = ctx.getSharedPreferences("flasher", MODE_PRIVATE);
            long bytes = p.getLong("resume_bytes", 0);
            String uri = p.getString("resume_uri", null);
            if (bytes <= 0 || uri == null || uri.isEmpty()) return;
            Job job = new Job();
            job.uri = Uri.parse(uri);
            job.fileName = p.getString("resume_name", null);
            job.fileSize = p.getLong("resume_size", -1);
            // The offset is decoded bytes and can exceed the archive size.
            job.resumeDrive = p.getString("resume_drive", null);
            job.options.resumeDigest = p.getString("resume_digest", null);
            if (job.resumeDrive == null || job.options.resumeDigest == null ||
                    !Detector.MODE_RAW.equals(p.getString("resume_mode", null))) {
                clearResumePrefs(ctx);
                return;
            }
            job.resumeBytes = bytes;
            String mode = p.getString("resume_mode", Detector.MODE_RAW);
            job.options.mode = mode == null ? Detector.MODE_RAW : mode;
            job.options.verify = p.getBoolean("resume_verify", true);
            job.options.gpt = p.getBoolean("resume_gpt", false);
            String fs = p.getString("resume_fs", "FAT32");
            job.options.fs = fs == null ? "FAT32" : fs;
            String scheme = p.getString("resume_scheme", null);
            job.options.scheme = scheme != null ? scheme
                    : (job.options.gpt ? "GPT" : "MBR");
            String target = p.getString("resume_target", "UEFI+BIOS");
            job.options.target = target == null ? "UEFI+BIOS" : target;
            lastJob = job;
            synchronized (state) {
                state.finished = true;
                state.error = null;
                state.phase = "interrupted";
                state.done = bytes;
                state.writeDone = bytes;
                state.total = job.fileSize;
                state.canResume = true;
                state.resumeBytes = bytes;
                state.formatOnly = false;
            }
        } catch (Exception e) {
            // Wrong-typed/corrupt resume values: drop them, start clean.
            try { clearResumePrefs(ctx); } catch (Exception ignored) { }
            lastJob = null;
        }
    }

    public static void start(final Context ctx, final Job job) {
        boolean windows = job.multiItems == null && job.uri != null &&
                Detector.MODE_WINDOWS.equals(job.options.mode) && job.options.persistenceBytes == 0;
        if ((windows || job.formatOnly) && ctx instanceof android.app.Activity) {
            final android.app.Activity a = (android.app.Activity) ctx;
            a.getWindow().clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            new android.app.AlertDialog.Builder(a)
                .setTitle(S.t("اختر نظام الملفات", "Choose file system"))
                .setMessage(job.formatOnly ?
                        S.t("تهيئة NTFS تنشئ قسم بيانات باسم BARQ. سيُمسح محتوى الفلاشة.",
                            "NTFS creates a BARQ data volume. The drive will be erased.") :
                        S.t("خيار NTFS ينشئ قسم FAT32 لإقلاع UEFI وقسم NTFS لملف install.wim أو install.esd. يتطلب قطاع 512 بايت. ستُمسح الفلاشة.",
                            "NTFS creates a FAT32 UEFI boot partition and an NTFS partition for install.wim or install.esd. Requires 512-byte sectors. The drive will be erased."))
                .setPositiveButton(job.options.fs,new android.content.DialogInterface.OnClickListener() {
                    public void onClick(android.content.DialogInterface d,int which) { launch(ctx,job); }
                })
                .setNeutralButton(job.formatOnly ? "NTFS" : "FAT32 + NTFS",
                        new android.content.DialogInterface.OnClickListener() {
                    public void onClick(android.content.DialogInterface d,int which) {
                        job.options.fs="NTFS";
                        launch(ctx,job);
                    }
                })
                .setNegativeButton(S.cancel(),null).show();
            return;
        }
        launch(ctx,job);
    }

    private static void launch(Context ctx, Job job) {
        if (state.running || pendingJob != null) return;
        pendingJob = job;
        Intent i = new Intent(ctx, FlashService.class);
        ctx.startForegroundService(i);
    }
}
