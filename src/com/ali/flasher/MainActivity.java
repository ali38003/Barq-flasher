package com.ali.flasher;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.OpenableColumns;
import android.view.Gravity;
import android.view.WindowManager;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.SeekBar;
import android.text.InputFilter;
import android.text.method.DigitsKeyListener;
import android.text.InputType;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.inputmethod.InputMethodManager;
import android.content.ClipData;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public class MainActivity extends Activity {
    private static final int BG = 0xFF050308;
    private static final int CARD = 0xFF1A1026;
    private static final int ACCENT = 0xFFB366FF;
    private static final int BLUE = 0xFF8B5CF6;
    private static final int PURPLE = 0xFFD8B4FE;
    private static final int AMBER = 0xFFFFC24B;
    private static final int TEXT = 0xFFF5F0FF;
    private static final int MUTED = 0xFFB8A6D9;
    private static final String ACTION_USB_PERMISSION = "com.ali.flasher.USB_PERMISSION";
    private static final int REQ_FILE = 42;
    private static final int REQ_MULTI = 43;
    private static final int REQ_DECRYPT_PICK = 44;
    private static final int REQ_DECRYPT_SAVE = 45;
    private static boolean sessionUnlocked = false;

    private UsbManager usbManager;
    private Uri fileUri;
    private String fileName;
    private long fileSize = -1;
    private Detector.Result detected;
    private UsbDevice drive;
    private String driveName;
    private long driveCapacity = -1;
    private boolean probing;
    private boolean scanPending;

    private TextView fileInfo, autoInfo, driveInfo, progressInfo, hashInfo;
    private BarView driveBar;
    private GaugeView gauge;
    private LinearLayout progressCard, deviceChips;
    private Button flashBtn, resumeBtn, cancelBtn;
    private LinearLayout multiCard, multiList, pinOverlay;
    // Rufus-order sections (1.5.0)
    private LinearLayout singleBootBox, multiBootBox, singlePersistBox;
    private LinearLayout singleSchemeRow, multiSchemeRow, singleFsRow, multiFsRow;
    private LinearLayout singleModeBox, multiSystemsCard;
    private EditText volumeLabelField;
    private TextView persistValue, volumeNote;
    private SeekBar singlePersistSeek;
    private CheckBox quickBox, badBlocksBox;
    private Spinner clusterSpin, multiClusterSpin;
    private Button closeBtn;
    private int singlePersistHalfGb = 0;
    private String volumeLabel = "ALI FLASH";
    private boolean advDriveOpen = true, advFormatOpen = true;
    private boolean updatingLabelField = false;
    // ISOHybrid write choice: 0 = ISO file copy, 1 = DD raw (recommended).
    private LinearLayout hybridBox;
    private Button hybridIsoBtn, hybridDdBtn;
    private int hybridWriteMode = 1;
    private TextView multiTotal, pinTitle, pinDots;
    private BarView multiBar;
    private Button singleTab, multiTab, startMultiBtn, addExistingBtn;
    private LinearLayout existingList;
    private TextView existingInfo;
    private VentoyAdd.Existing existing;
    private boolean multiMode = false;
    private String pinEntered = "";
    private int pinLength = 4;
    private PinCallback pinCallback;
    private Uri pendingDecryptUri;
    private String pendingDecryptPin;

    interface PinCallback { void onPin(String pin); }

    static class MultiUiItem {
        Uri uri; String name; long size;
        int persistHalfGb = 0;
        int targetPos = 0; // 0 auto, 1 UEFI+BIOS, 2 UEFI, 3 BIOS
        Detector.Result detected;
        // Per-system settings: each card owns these independently.
        boolean expanded = true;
        boolean encrypt = false;
        int pinLen = 4;            // 4 or 6, this system only
        String pin = "";           // memory only, never saved to prefs
        String pinConfirm = "";
    }
    private final java.util.List<MultiUiItem> multiItems =
            new java.util.ArrayList<MultiUiItem>();
    private CheckBox verifyBox, hashBox;
    private Spinner modeSpin, schemeSpin, fsSpin, targetSpin;
    private Spinner multiSchemeSpin, multiFsSpin, multiTargetSpin;
    private TextView effectiveInfo, multiEffectiveInfo;
    private ScrollView mainScroll, helpScroll;

    private final BroadcastReceiver usbReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            String a = i.getAction();
            if (ACTION_USB_PERMISSION.equals(a)) {
                UsbDevice d = i.getParcelableExtra(UsbManager.EXTRA_DEVICE);
                boolean granted = i.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false);
                if (granted && d != null) {
                    drive = d;
                    probeDrive();
                    if (scanPending) { scanPending = false; scanExisting(); }
                }
                refreshDrives();
            } else {
                refreshDrives();
            }
        }
    };


    private final FlashService.Listener stateListener = new FlashService.Listener() {
        @Override public void onState(final FlashService.State s) {
            runOnUiThread(new Runnable() {
                @Override public void run() { renderState(s); }
            });
        }
    };

    /** Keep the screen on only while a flash job is running. */
    private void applyKeepScreenOn(boolean running) {
        if (running) {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        } else {
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }
    }

    /** Start a job in the foreground service; ask for the notification
     *  permission only now (when it is actually needed), with a short why.
     *  Flashing proceeds either way; without it the progress notification
     *  simply stays hidden. */
    private boolean bindConfirmedDrive(FlashService.Job job, UsbDevice selected, long capacity) {
        if (selected == null || drive == null || selected.getDeviceId() != drive.getDeviceId()) {
            Toast.makeText(this, S.noDrive(), Toast.LENGTH_LONG).show();
            return false;
        }
        job.device = selected;
        job.expectedCapacity = capacity;
        return true;
    }

    private void startFlashService(FlashService.Job job) {
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                        != PackageManager.PERMISSION_GRANTED) {
            Toast.makeText(this, S.notifWhy(), Toast.LENGTH_LONG).show();
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1);
        }
        applyKeepScreenOn(true);
        FlashService.start(this, job);
    }

    // Startup must never crash on a corrupt / wrong-typed saved value:
    // fall back to the default and drop the bad key.
    private boolean prefBool(String key, boolean def) {
        try {
            return getSharedPreferences("flasher", MODE_PRIVATE).getBoolean(key, def);
        } catch (Exception e) {
            try { getSharedPreferences("flasher", MODE_PRIVATE).edit().remove(key).apply(); }
            catch (Exception ignored) { }
            return def;
        }
    }

    private int prefPinLength() {
        int len;
        try {
            len = getSharedPreferences("flasher", MODE_PRIVATE).getInt("pin_length", 4);
        } catch (Exception e) {
            len = 4;
            try { getSharedPreferences("flasher", MODE_PRIVATE).edit()
                    .remove("pin_length").apply(); } catch (Exception ignored) { }
        }
        return (len == 6) ? 6 : 4;
    }

    private String prefString(SharedPreferences prefs, String key) {
        try {
            String v = prefs.getString(key, "");
            return v == null ? "" : v;
        } catch (Exception e) {
            return "";
        }
    }

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        S.ar = prefBool("arabic", true);
        try {
            hybridWriteMode = getSharedPreferences("flasher", MODE_PRIVATE)
                    .getInt("hybrid_write_mode", 1) == 0 ? 0 : 1;
        } catch (Exception e) { hybridWriteMode = 1; }
        usbManager = (UsbManager) getSystemService(USB_SERVICE);
        buildUi();
        maybeLock();
        IntentFilter f = new IntentFilter();
        f.addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED);
        f.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
        f.addAction(ACTION_USB_PERMISSION);
        registerReceiver(usbReceiver, f, Context.RECEIVER_NOT_EXPORTED);
        FlashService.listener = stateListener;
        refreshDrives();
        FlashService.restoreResumeState(this);
        if (FlashService.lastJob != null && fileUri == null
                && FlashService.lastJob.uri != null) {
            fileUri = FlashService.lastJob.uri;
            fileName = FlashService.lastJob.fileName;
            fileSize = FlashService.lastJob.fileSize;
            if (fileName != null) {
                fileInfo.setText("💿 " + fileName + "\n" + S.size() + ": " + fmtSize(fileSize));
                fileInfo.setTextColor(TEXT);
            }
        }
        if (FlashService.state.running || FlashService.state.finished)
            renderState(FlashService.state);
        handleUsbIntent(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        handleUsbIntent(intent);
        refreshDrives();
    }

    private void handleUsbIntent(Intent intent) {
        if (intent != null && UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(intent.getAction())) {
            UsbDevice d = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
            if (d != null && UsbMassStorage.isMassStorage(d)) {
                drive = d;
                if (usbManager.hasPermission(d)) probeDrive();
                refreshDrives();
            }
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        // Returning from another app: reattach to the still-running job.
        FlashService.listener = stateListener;
        applyKeepScreenOn(FlashService.state.running);
        if (FlashService.state.running || FlashService.state.finished)
            renderState(FlashService.state);
    }

    @Override
    protected void onDestroy() {
        // Closing the UI never cancels the job; it lives in FlashService.
        try { unregisterReceiver(usbReceiver); } catch (Exception ignored) { }
        if (FlashService.listener == stateListener) FlashService.listener = null;
        applyKeepScreenOn(false);
        super.onDestroy();
    }

    // ---------------- UI construction ----------------
    // Compact UI only: all dp sizes/paddings/margins scaled down, nothing added/removed.
    private int dp(int v) {
        if (v == 0) return 0;
        return Math.max(1, (int) Math.round(v * 0.78f * getResources().getDisplayMetrics().density));
    }

    private GradientDrawable rounded(int color, int radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(radiusDp));
        return g;
    }

    private int contentWidth() {
        int screen = getResources().getDisplayMetrics().widthPixels;
        return Math.min(screen, dp(923));
    }

    private LinearLayout.LayoutParams centeredColumn(int height, float weight) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                contentWidth(), height, weight);
        lp.gravity = Gravity.CENTER_HORIZONTAL;
        return lp;
    }

    private void normalizeButton(Button b) {
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setIncludeFontPadding(false);
        b.setGravity(Gravity.CENTER);
        b.setAllCaps(false);
    }

    private void normalizeCheckBox(CheckBox c) {
        c.setMinHeight(dp(48));
        c.setMinimumHeight(dp(48));
        c.setIncludeFontPadding(false);
        c.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        c.setTextAlignment(View.TEXT_ALIGNMENT_VIEW_START);
        c.setPadding(dp(4), dp(6), dp(4), dp(6));
    }

    private TextView text(String s, int sizeSp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(Math.max(11f, sizeSp * 0.84f));
        t.setTextColor(color);
        t.setIncludeFontPadding(false);
        t.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        t.setTextAlignment(View.TEXT_ALIGNMENT_VIEW_START);
        if (bold) t.setTypeface(t.getTypeface(), android.graphics.Typeface.BOLD);
        return t;
    }

    private LinearLayout card(LinearLayout parent, String title) {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setBackground(rounded(CARD, 18));
        c.setPadding(dp(16), dp(14), dp(16), dp(14));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, 0, dp(12));
        c.setLayoutParams(lp);
        if (title != null) {
            TextView t = text(title, 17, ACCENT, true);
            t.setPadding(0, 0, 0, dp(10));
            t.setLayoutParams(new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT));
            c.addView(t);
        }
        parent.addView(c);
        c.setAlpha(0f);
        c.setTranslationY(dp(14));
        c.animate().alpha(1f).translationY(0).setDuration(420).start();
        return c;
    }

    private Button bigButton(String label, int bg, int fg) {
        Button b = new Button(this);
        b.setText(label);
        b.setTextSize(14.5f);
        b.setTextColor(fg);
        b.setBackground(rounded(bg, 14));
        normalizeButton(b);
        b.setMinHeight(dp(52));
        b.setMinimumHeight(dp(52));
        b.setPadding(dp(16), dp(12), dp(16), dp(12));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(6), 0, dp(6));
        b.setLayoutParams(lp);
        b.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                v.animate().scaleX(0.97f).scaleY(0.97f).setDuration(90)
                        .withEndAction(new Runnable() {
                            @Override public void run() {
                                v.animate().scaleX(1f).scaleY(1f).setDuration(120).start();
                            }
                        }).start();
            }
        });
        return b;
    }

    private TextView fieldLabel(String label) {
        TextView t = text(label, 14, MUTED, false);
        t.setPadding(0, dp(10), 0, dp(4));
        return t;
    }

    private Spinner makeSpinner(String[] items) {
        Spinner sp = new Spinner(this);
        ArrayAdapter<String> ad = new ArrayAdapter<String>(this,
                android.R.layout.simple_spinner_item, items) {
            @Override public View getView(int pos, View convert, ViewGroup parent) {
                TextView t = (TextView) super.getView(pos, convert, parent);
                t.setTextColor(TEXT);
                t.setTextSize(13.5f);
                t.setPadding(dp(12), dp(10), dp(12), dp(10));
                return t;
            }
            @Override public View getDropDownView(int pos, View convert, ViewGroup parent) {
                TextView t = (TextView) super.getDropDownView(pos, convert, parent);
                t.setTextColor(TEXT);
                t.setTextSize(14.5f);
                t.setBackgroundColor(0xFF241536);
                t.setPadding(dp(14), dp(14), dp(14), dp(14));
                return t;
            }
        };
        ad.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        sp.setAdapter(ad);
        sp.setBackground(rounded(0xFF2A1B3D, 12));
        sp.setMinimumHeight(dp(52));
        return sp;
    }

    /** Rufus-style side-by-side pair: label above each spinner. */
    private Spinner[] addPairSpinners(LinearLayout parent, String label1,
            String[] items1, String label2, String[] items2) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        Spinner[] out = new Spinner[2];
        String[] labels = {label1, label2};
        String[][] all = {items1, items2};
        for (int i = 0; i < 2; i++) {
            LinearLayout colBox = new LinearLayout(this);
            colBox.setOrientation(LinearLayout.VERTICAL);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            if (i == 1) lp.setMarginStart(dp(10));
            colBox.setLayoutParams(lp);
            colBox.addView(fieldLabel(labels[i]));
            out[i] = makeSpinner(all[i]);
            out[i].setLayoutParams(new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT));
            colBox.addView(out[i]);
            row.addView(colBox);
        }
        parent.addView(row);
        return out;
    }

    /** Collapsible advanced section (Rufus Show/Hide), state survives rebuild. */
    private LinearLayout addCollapsible(LinearLayout parent, final String title,
                                        final boolean driveSection) {
        final Button toggle = bigButton("", 0xFF2A1B3D, ACCENT);
        toggle.setTextSize(12.5f);
        toggle.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        parent.addView(toggle);
        final LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackground(rounded(0xFF241536, 14));
        box.setPadding(dp(12), dp(10), dp(12), dp(10));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(4), 0, dp(4));
        box.setLayoutParams(lp);
        parent.addView(box);
        boolean open = driveSection ? advDriveOpen : advFormatOpen;
        box.setVisibility(open ? View.VISIBLE : View.GONE);
        toggle.setText((open ? "▾ " : "▸ ")
                + (open ? S.hideSection(title) : S.showSection(title)));
        toggle.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                boolean now = box.getVisibility() != View.VISIBLE;
                if (driveSection) advDriveOpen = now; else advFormatOpen = now;
                box.setVisibility(now ? View.VISIBLE : View.GONE);
                toggle.setText((now ? "▾ " : "▸ ")
                        + (now ? S.hideSection(title) : S.showSection(title)));
            }
        });
        return box;
    }

    private CheckBox makeCheckBox(String label, boolean checked) {
        CheckBox c = new CheckBox(this);
        c.setText(label);
        c.setTextColor(TEXT);
        c.setTextSize(13.5f);
        normalizeCheckBox(c);
        c.setChecked(checked);
        return c;
    }

    private String[] clusterItems() {
        return new String[]{S.clusterAuto(), "4 KB", "8 KB", "16 KB",
                "32 KB (Default)", "64 KB"};
    }

    private int clusterKbOf(Spinner sp) {
        if (sp == null) return 0;
        int[] vals = {0, 4, 8, 16, 32, 64};
        int pos = sp.getSelectedItemPosition();
        return pos >= 0 && pos < vals.length ? vals[pos] : 0;
    }

    private String sanitizeLabel(String raw) {
        String v = raw == null ? "" : raw.toUpperCase(Locale.US)
                .replaceAll("[^A-Z0-9 _\\-]", "").trim();
        if (v.length() > 11) v = v.substring(0, 11).trim();
        return v.isEmpty() ? "ALI FLASH" : v;
    }

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG);
        root.setLayoutDirection(S.ar ? View.LAYOUT_DIRECTION_RTL : View.LAYOUT_DIRECTION_LTR);

        // Header
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(16), dp(14), dp(16), dp(4));
        header.setLayoutParams(centeredColumn(
                ViewGroup.LayoutParams.WRAP_CONTENT, 0f));
        LinearLayout titles = new LinearLayout(this);
        titles.setOrientation(LinearLayout.VERTICAL);
        titles.setLayoutParams(new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        titles.addView(text("⚡ " + S.appName(), 26, ACCENT, true));
        titles.addView(text(S.tagline(), 13, MUTED, false));
        header.addView(titles);
        Button lang = new Button(this);
        lang.setText(S.langBtn());
        lang.setTextColor(TEXT);
        lang.setBackground(rounded(0xFF2A1B3D, 12));
        normalizeButton(lang);
        lang.setMinHeight(dp(44));
        lang.setMinimumHeight(dp(44));
        lang.setPadding(dp(14), dp(8), dp(14), dp(8));
        lang.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { toggleLanguage(); }
        });
        header.addView(lang);
        root.addView(header);

        // Main scroll
        mainScroll = new ScrollView(this);
        mainScroll.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(14), dp(10), dp(14), dp(10));
        FrameLayout.LayoutParams colLp = new FrameLayout.LayoutParams(
                contentWidth(), ViewGroup.LayoutParams.WRAP_CONTENT);
        colLp.gravity = Gravity.CENTER_HORIZONTAL;
        col.setLayoutParams(colLp);
        mainScroll.addView(col);
        root.addView(mainScroll);

        // Mode toggle: single / multi-boot
        LinearLayout tabs = new LinearLayout(this);
        tabs.setOrientation(LinearLayout.HORIZONTAL);
        singleTab = bigButton(S.singleMode(), ACCENT, 0xFF1A052E);
        LinearLayout.LayoutParams stLp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        stLp.setMargins(0, dp(6), 0, dp(6));
        singleTab.setLayoutParams(stLp);
        singleTab.setTextSize(12.5f);
        multiTab = bigButton(S.multiMode(), 0xFF2A1B3D, TEXT);
        multiTab.setTextSize(12.5f);
        LinearLayout.LayoutParams mtLp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        mtLp.setMargins(0, dp(6), 0, dp(6));
        mtLp.setMarginStart(dp(10));
        multiTab.setLayoutParams(mtLp);
        singleTab.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { setMultiMode(false); }
        });
        multiTab.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { setMultiMode(true); }
        });
        tabs.addView(singleTab);
        tabs.addView(multiTab);
        col.addView(tabs);

        // ===== 1) Drive Properties (Rufus order) =====
        LinearLayout c1 = card(col, S.driveProps());
        c1.addView(fieldLabel(S.device()));
        deviceChips = new LinearLayout(this);
        deviceChips.setOrientation(LinearLayout.HORIZONTAL);
        deviceChips.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        deviceChips.setPadding(0, 0, 0, dp(4));
        c1.addView(deviceChips);
        driveInfo = text(S.noDrive(), 15, MUTED, false);
        c1.addView(driveInfo);
        driveBar = new BarView(this);
        LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(14));
        barLp.setMargins(0, dp(10), 0, dp(4));
        driveBar.setLayoutParams(barLp);
        c1.addView(driveBar);

        c1.addView(fieldLabel(S.bootSelection()));
        // Single: file picker
        singleBootBox = new LinearLayout(this);
        singleBootBox.setOrientation(LinearLayout.VERTICAL);
        Button pick = bigButton("💿 " + S.pickFile() + "   SELECT", 0xFF3B2160, TEXT);
        pick.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { pickFile(); }
        });
        singleBootBox.addView(pick);
        fileInfo = text(S.noFile(), 15, MUTED, false);
        singleBootBox.addView(fileInfo);
        autoInfo = text("", 14, TEXT, false);
        autoInfo.setPadding(0, dp(8), 0, 0);
        singleBootBox.addView(autoInfo);
        // ISOHybrid write-mode choice (Rufus), right after boot selection.
        hybridBox = new LinearLayout(this);
        hybridBox.setOrientation(LinearLayout.VERTICAL);
        hybridBox.setBackground(rounded(0xFF241536, 14));
        hybridBox.setPadding(dp(12), dp(10), dp(12), dp(10));
        LinearLayout.LayoutParams hyLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        hyLp.setMargins(0, dp(10), 0, dp(4));
        hybridBox.setLayoutParams(hyLp);
        hybridBox.setVisibility(View.GONE);
        hybridBox.addView(text(S.hybridTitle(), 16, ACCENT, true));
        hybridIsoBtn = bigButton("💿 " + S.modeIso(), 0xFF2A1B3D, TEXT);
        hybridIsoBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { setHybridWriteMode(0); }
        });
        hybridBox.addView(hybridIsoBtn);
        hybridBox.addView(text(S.hybridIsoDesc(), 13, MUTED, false));
        hybridDdBtn = bigButton("🧱 " + S.modeDd(), ACCENT, 0xFF1A052E);
        hybridDdBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { setHybridWriteMode(1); }
        });
        hybridBox.addView(hybridDdBtn);
        hybridBox.addView(text(S.hybridDdDesc(), 13, MUTED, false));
        TextView hyRec = text(S.hybridRecommend(), 14, ACCENT, true);
        hyRec.setPadding(0, dp(8), 0, dp(2));
        hybridBox.addView(hyRec);
        singleBootBox.addView(hybridBox);
        c1.addView(singleBootBox);
        // Multi: hint + scan existing (system cards come after format options)
        multiBootBox = new LinearLayout(this);
        multiBootBox.setOrientation(LinearLayout.VERTICAL);
        multiBootBox.setVisibility(View.GONE);
        multiBootBox.addView(text(S.multiHint(), 14, MUTED, false));
        TextView splitInfo = text(S.driveVsSystem(), 14, ACCENT, true);
        splitInfo.setBackground(rounded(0xFF241536, 14));
        splitInfo.setPadding(dp(12), dp(10), dp(12), dp(10));
        LinearLayout.LayoutParams splitLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        splitLp.setMargins(0, dp(8), 0, dp(4));
        splitInfo.setLayoutParams(splitLp);
        multiBootBox.addView(splitInfo);
        c1.addView(multiBootBox);
        // Drive scan: works on the connected drive alone, in BOTH modes,
        // with no file selected.
        Button scanBtn = bigButton(S.scanExisting(), 0xFF2A1B3D, ACCENT);
        scanBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { scanExisting(); }
        });
        c1.addView(scanBtn);
        existingInfo = text("", 14, MUTED, false);
        c1.addView(existingInfo);
        existingList = new LinearLayout(this);
        existingList.setOrientation(LinearLayout.VERTICAL);
        c1.addView(existingList);

        // Persistent partition size (single; multi is per-system card)
        singlePersistBox = new LinearLayout(this);
        singlePersistBox.setOrientation(LinearLayout.VERTICAL);
        singlePersistBox.addView(fieldLabel(S.persistSize()));
        LinearLayout persistRow = new LinearLayout(this);
        persistRow.setOrientation(LinearLayout.HORIZONTAL);
        persistRow.setGravity(Gravity.CENTER_VERTICAL);
        singlePersistSeek = new SeekBar(this);
        singlePersistSeek.setMax(32); // 0..16GB in 0.5GB steps
        singlePersistSeek.setProgress(singlePersistHalfGb);
        singlePersistSeek.setLayoutParams(new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        persistRow.addView(singlePersistSeek);
        persistValue = text(singlePersistHalfGb == 0 ? S.noPersistence()
                : String.format(Locale.US, "%.1f GB", singlePersistHalfGb / 2.0),
                15, ACCENT, true);
        persistValue.setPadding(dp(10), 0, dp(10), 0);
        persistRow.addView(persistValue);
        singlePersistBox.addView(persistRow);
        singlePersistBox.addView(text(S.persistSingleNote(), 13, MUTED, false));
        singlePersistSeek.setOnSeekBarChangeListener(
                new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar sb, int progress,
                    boolean user) {
                singlePersistHalfGb = progress;
                persistValue.setText(progress == 0 ? S.noPersistence()
                        : String.format(Locale.US, "%.1f GB", progress / 2.0));
            }
            @Override public void onStartTrackingTouch(SeekBar sb) { }
            @Override public void onStopTrackingTouch(SeekBar sb) { }
        });
        c1.addView(singlePersistBox);

        // Partition scheme | Target system, side by side (Rufus)
        singleSchemeRow = new LinearLayout(this);
        singleSchemeRow.setOrientation(LinearLayout.VERTICAL);
        Spinner[] singlePair = addPairSpinners(singleSchemeRow, S.scheme(),
                new String[]{S.auto(), "MBR", "GPT"},
                S.targetSystem(),
                new String[]{S.auto(), "BIOS or UEFI", "UEFI", "BIOS"});
        schemeSpin = singlePair[0];
        targetSpin = singlePair[1];
        c1.addView(singleSchemeRow);
        multiSchemeRow = new LinearLayout(this);
        multiSchemeRow.setOrientation(LinearLayout.VERTICAL);
        multiSchemeRow.setVisibility(View.GONE);
        Spinner[] multiPair = addPairSpinners(multiSchemeRow, S.scheme(),
                new String[]{S.auto() + " (MBR)", "MBR", "GPT"},
                S.targetSystem(),
                new String[]{S.auto() + " (BIOS or UEFI)", "BIOS or UEFI",
                        "UEFI", "BIOS"});
        multiSchemeSpin = multiPair[0];
        multiTargetSpin = multiPair[1];
        c1.addView(multiSchemeRow);

        // Advanced drive properties (collapsible)
        LinearLayout advDriveBox = addCollapsible(c1, S.advDriveProps(), true);
        singleModeBox = new LinearLayout(this);
        singleModeBox.setOrientation(LinearLayout.VERTICAL);
        modeSpin = addSpinner(singleModeBox, S.mode(),
                new String[]{S.auto(), S.modeDd(), S.modeWindows(), S.modeIso()});
        singleModeBox.addView(text(S.advancedHint(), 13, MUTED, false));
        effectiveInfo = text("", 14, ACCENT, true);
        effectiveInfo.setPadding(0, dp(10), 0, dp(2));
        singleModeBox.addView(effectiveInfo);
        advDriveBox.addView(singleModeBox);
        multiEffectiveInfo = text("", 14, ACCENT, true);
        multiEffectiveInfo.setPadding(0, dp(6), 0, dp(2));
        multiEffectiveInfo.setVisibility(View.GONE);
        advDriveBox.addView(multiEffectiveInfo);
        advDriveBox.addView(text(S.advDriveNote(), 13, MUTED, false));
        AdapterView.OnItemSelectedListener advListener =
                new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> p, View v, int i, long id) {
                renderEffective();
            }
            @Override public void onNothingSelected(AdapterView<?> p) { }
        };
        modeSpin.setOnItemSelectedListener(advListener);
        schemeSpin.setOnItemSelectedListener(advListener);
        targetSpin.setOnItemSelectedListener(advListener);
        AdapterView.OnItemSelectedListener multiAdvListener =
                new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> p, View v, int i, long id) {
                renderMultiEffective();
                renderMulti(); // refresh conflict warnings on every card
            }
            @Override public void onNothingSelected(AdapterView<?> p) { }
        };
        multiSchemeSpin.setOnItemSelectedListener(multiAdvListener);
        multiTargetSpin.setOnItemSelectedListener(multiAdvListener);

        // ===== 2) Format Options (Rufus order) =====
        LinearLayout c2 = card(col, S.formatOptions());
        c2.addView(fieldLabel(S.volumeLabel()));
        volumeLabelField = new EditText(this);
        volumeLabelField.setText(volumeLabel);
        volumeLabelField.setTextColor(TEXT);
        volumeLabelField.setHintTextColor(MUTED);
        volumeLabelField.setTextSize(14.5f);
        volumeLabelField.setBackground(rounded(0xFF241236, 12));
        volumeLabelField.setPadding(dp(14), dp(12), dp(14), dp(12));
        volumeLabelField.setFilters(new InputFilter[]{
                new InputFilter.LengthFilter(11),
                new InputFilter.AllCaps()});
        volumeLabelField.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        volumeLabelField.addTextChangedListener(new TextWatcher() {
            @Override public void afterTextChanged(Editable e) {
                if (!updatingLabelField) volumeLabel = e.toString();
            }
            @Override public void beforeTextChanged(CharSequence s2, int st,
                    int c, int af) { }
            @Override public void onTextChanged(CharSequence s2, int st,
                    int b, int c) { }
        });
        c2.addView(volumeLabelField);
        volumeNote = text("", 13, MUTED, false);
        c2.addView(volumeNote);
        // File system | Cluster size, side by side (Rufus)
        singleFsRow = new LinearLayout(this);
        singleFsRow.setOrientation(LinearLayout.VERTICAL);
        Spinner[] singleFsPair = addPairSpinners(singleFsRow, S.fs(),
                new String[]{S.auto(), "FAT32", "exFAT"},
                S.clusterSize(), clusterItems());
        fsSpin = singleFsPair[0];
        clusterSpin = singleFsPair[1];
        c2.addView(singleFsRow);
        multiFsRow = new LinearLayout(this);
        multiFsRow.setOrientation(LinearLayout.VERTICAL);
        multiFsRow.setVisibility(View.GONE);
        Spinner[] multiFsPair = addPairSpinners(multiFsRow, S.fs(),
                new String[]{S.auto() + " (exFAT)", "exFAT", "FAT32"},
                S.clusterSize(), clusterItems());
        multiFsSpin = multiFsPair[0];
        multiClusterSpin = multiFsPair[1];
        c2.addView(multiFsRow);
        fsSpin.setOnItemSelectedListener(advListener);
        multiFsSpin.setOnItemSelectedListener(multiAdvListener);
        // Advanced format options (collapsible)
        LinearLayout advFormatBox = addCollapsible(c2, S.advFormatOpts(), false);
        quickBox = makeCheckBox(S.quickFormat(), true);
        advFormatBox.addView(quickBox);
        advFormatBox.addView(text(S.quickFormatNote(), 13, MUTED, false));
        badBlocksBox = makeCheckBox(S.badBlocks(), false);
        advFormatBox.addView(badBlocksBox);
        advFormatBox.addView(text(S.badBlocksNote(), 13, MUTED, false));
        verifyBox = makeCheckBox(S.verifyOpt(), true);
        advFormatBox.addView(verifyBox);
        hashBox = makeCheckBox(S.hashOpt(), false);
        advFormatBox.addView(hashBox);
        hashInfo = text("", 12, MUTED, false);
        advFormatBox.addView(hashInfo);

        // ===== Multi: system cards after drive settings, before Status =====
        multiSystemsCard = card(col, S.systemsSection());
        multiCard = multiSystemsCard;
        multiSystemsCard.setVisibility(View.GONE);
        multiList = new LinearLayout(this);
        multiList.setOrientation(LinearLayout.VERTICAL);
        multiSystemsCard.addView(multiList);
        Button plusBtn = bigButton(S.addOneMore(), 0xFF3B2160, TEXT);
        plusBtn.setTextSize(16.5f);
        plusBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { pickMultiFiles(); }
        });
        multiSystemsCard.addView(plusBtn);
        Button smartBtn = bigButton(S.smartDistribute(), 0xFF2A1B3D, ACCENT);
        smartBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { smartDistribute(); }
        });
        multiSystemsCard.addView(smartBtn);
        multiBar = new BarView(this);
        LinearLayout.LayoutParams mbLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(14));
        mbLp.setMargins(0, dp(10), 0, dp(4));
        multiBar.setLayoutParams(mbLp);
        multiSystemsCard.addView(multiBar);
        multiTotal = text("", 15, TEXT, true);
        multiTotal.setPadding(0, dp(2), 0, dp(8));
        multiSystemsCard.addView(multiTotal);
        Button decryptBtn = bigButton(S.decryptFile(), 0xFF2A1B3D, MUTED);
        decryptBtn.setTextSize(12);
        decryptBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { pickDecryptFile(); }
        });
        multiSystemsCard.addView(decryptBtn);

        // ===== 3) Status + START / CLOSE (Rufus order) =====
        progressCard = card(col, S.status());
        gauge = new GaugeView(this);
        LinearLayout.LayoutParams gLp = new LinearLayout.LayoutParams(dp(190), dp(190));
        gLp.gravity = Gravity.CENTER_HORIZONTAL;
        gauge.setLayoutParams(gLp);
        progressCard.addView(gauge);
        gauge.setPercent(0, "0%", S.ready());
        progressInfo = text(S.ready(), 15, TEXT, true);
        progressInfo.setGravity(Gravity.CENTER);
        progressCard.addView(progressInfo);
        resumeBtn = bigButton(S.resumeBtn(), ACCENT, 0xFF1A052E);
        resumeBtn.setTextSize(15);
        resumeBtn.setVisibility(View.GONE);
        resumeBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { confirmResume(); }
        });
        progressCard.addView(resumeBtn);
        LinearLayout startRow = new LinearLayout(this);
        startRow.setOrientation(LinearLayout.HORIZONTAL);
        flashBtn = bigButton("⚡ " + S.start(), ACCENT, 0xFF1A052E);
        flashBtn.setTextSize(16.5f);
        flashBtn.setLayoutParams(new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        flashBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { confirmFlash(); }
        });
        startRow.addView(flashBtn);
        startMultiBtn = bigButton("⚡ " + S.start(), ACCENT, 0xFF1A052E);
        startMultiBtn.setTextSize(16.5f);
        startMultiBtn.setVisibility(View.GONE);
        startMultiBtn.setLayoutParams(new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        startMultiBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { confirmMulti(); }
        });
        startRow.addView(startMultiBtn);
        cancelBtn = bigButton(S.cancel(), 0xFF2A1030, 0xFFFF9B9B);
        cancelBtn.setVisibility(View.GONE);
        LinearLayout.LayoutParams cancelLp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        cancelLp.setMarginStart(dp(10));
        cancelBtn.setLayoutParams(cancelLp);
        cancelBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { FlashService.cancel(); }
        });
        startRow.addView(cancelBtn);
        closeBtn = bigButton(S.close(), 0xFF2A1B3D, TEXT);
        closeBtn.setTextSize(15);
        LinearLayout.LayoutParams closeLp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        closeLp.setMarginStart(dp(10));
        closeBtn.setLayoutParams(closeLp);
        closeBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { finish(); }
        });
        startRow.addView(closeBtn);
        progressCard.addView(startRow);
        addExistingBtn = bigButton(S.addNoErase(), 0xFF3B2160, ACCENT);
        addExistingBtn.setTextSize(15);
        addExistingBtn.setVisibility(View.GONE);
        addExistingBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { confirmMultiAdd(); }
        });
        progressCard.addView(addExistingBtn);

        // Help scroll (hidden)
        helpScroll = new ScrollView(this);
        helpScroll.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        helpScroll.setVisibility(View.GONE);
        LinearLayout helpCol = new LinearLayout(this);
        helpCol.setOrientation(LinearLayout.VERTICAL);
        helpCol.setPadding(dp(16), dp(10), dp(16), dp(16));
        FrameLayout.LayoutParams helpLp = new FrameLayout.LayoutParams(
                contentWidth(), ViewGroup.LayoutParams.WRAP_CONTENT);
        helpLp.gravity = Gravity.CENTER_HORIZONTAL;
        helpCol.setLayoutParams(helpLp);
        Button back = bigButton(S.back(), 0xFF2A1B3D, TEXT);
        back.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showHelp(false); }
        });
        helpCol.addView(back);
        helpCol.addView(text(S.helpTitle(), 22, ACCENT, true));
        TextView body = text(S.helpBody(), 16, TEXT, false);
        body.setLineSpacing(0, 1.35f);
        body.setPadding(0, dp(10), 0, 0);
        helpCol.addView(body);
        helpScroll.addView(helpCol);
        root.addView(helpScroll);

        // Bottom bar: restore + help
        LinearLayout bottom = new LinearLayout(this);
        bottom.setOrientation(LinearLayout.HORIZONTAL);
        bottom.setPadding(dp(14), dp(6), dp(14), dp(14));
        bottom.setGravity(Gravity.CENTER_VERTICAL);
        bottom.setLayoutParams(centeredColumn(
                ViewGroup.LayoutParams.WRAP_CONTENT, 0f));
        Button restore = bigButton(S.restoreBtn(), 0xFF2A1B3D, TEXT);
        restore.setLayoutParams(new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        restore.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { confirmRestore(); }
        });
        Button help = bigButton(S.helpBtn(), 0xFF2A1B3D, ACCENT);
        LinearLayout.LayoutParams hLp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        hLp.setMargins(0, dp(6), 0, dp(6));
        hLp.setMarginStart(dp(10));
        help.setLayoutParams(hLp);
        help.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showHelp(true); }
        });
        Button pinBtn = bigButton(S.pinLock(), 0xFF2A1B3D, ACCENT);
        LinearLayout.LayoutParams pLp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        pLp.setMargins(0, dp(6), 0, dp(6));
        pLp.setMarginStart(dp(10));
        pinBtn.setLayoutParams(pLp);
        pinBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { pinSettings(); }
        });
        restore.setTextSize(12);
        help.setTextSize(12);
        pinBtn.setTextSize(12);
        LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        rLp.setMargins(0, dp(6), 0, dp(6));
        restore.setLayoutParams(rLp);
        bottom.addView(restore);
        bottom.addView(help);
        bottom.addView(pinBtn);
        root.addView(bottom);

        FrameLayout frame = new FrameLayout(this);
        frame.addView(root);
        pinOverlay = buildPinOverlay();
        pinOverlay.setVisibility(View.GONE);
        frame.addView(pinOverlay);
        setContentView(frame);
        renderEffective();
        renderMultiEffective();
    }

    // Language switch redraws texts only: rebuild the views inside the same
    // Activity instead of recreate(), so every state field survives —
    // picked file(s) and their URIs/permissions, multi items with their
    // persistence sliders, selected drive, existing-Ventoy scan, tab.
    // View-only state is captured before the rebuild and restored after.
    // Per-system settings live on each MultiUiItem (boot, persistence,
    // encryption on/off, PIN length, expanded) and survive the rebuild;
    // typed PINs stay in memory only, never in prefs.
    private void setHybridWriteMode(int mode) {
        hybridWriteMode = mode == 0 ? 0 : 1;
        getSharedPreferences("flasher", MODE_PRIVATE).edit()
                .putInt("hybrid_write_mode", hybridWriteMode).apply();
        styleHybridButtons();
        renderEffective();
    }

    private void styleHybridButtons() {
        if (hybridIsoBtn == null || hybridDdBtn == null) return;
        boolean iso = hybridWriteMode == 0;
        hybridIsoBtn.setBackground(rounded(iso ? ACCENT : 0xFF2A1B3D, 14));
        hybridIsoBtn.setTextColor(iso ? 0xFF1A052E : TEXT);
        hybridIsoBtn.setText((iso ? "● 💿 " : "○ 💿 ") + S.modeIso());
        hybridDdBtn.setBackground(rounded(iso ? 0xFF2A1B3D : ACCENT, 14));
        hybridDdBtn.setTextColor(iso ? TEXT : 0xFF1A052E);
        hybridDdBtn.setText((iso ? "○ 🧱 " : "● 🧱 ") + S.modeDd()
                + " ⭐");
    }

    private String modeLabel(String mode) {
        if (Detector.MODE_WINDOWS.equals(mode)) return S.modeWindows();
        if (Detector.MODE_ISO.equals(mode)) return S.modeIso();
        return S.modeDd();
    }

    private void toggleLanguage() {
        int modePos = modeSpin != null ? modeSpin.getSelectedItemPosition() : 0;
        int schemePos = schemeSpin != null ? schemeSpin.getSelectedItemPosition() : 0;
        int fsPos = fsSpin != null ? fsSpin.getSelectedItemPosition() : 0;
        int targetPos = targetSpin != null ? targetSpin.getSelectedItemPosition() : 0;
        int mSchemePos = multiSchemeSpin != null
                ? multiSchemeSpin.getSelectedItemPosition() : 0;
        int mFsPos = multiFsSpin != null ? multiFsSpin.getSelectedItemPosition() : 0;
        int mTargetPos = multiTargetSpin != null
                ? multiTargetSpin.getSelectedItemPosition() : 0;
        boolean verifyOn = verifyBox == null || verifyBox.isChecked();
        boolean hashOn = hashBox != null && hashBox.isChecked();
        boolean quickOn = quickBox == null || quickBox.isChecked();
        boolean badOn = badBlocksBox != null && badBlocksBox.isChecked();
        int clusterPos = clusterSpin != null
                ? clusterSpin.getSelectedItemPosition() : 0;
        int mClusterPos = multiClusterSpin != null
                ? multiClusterSpin.getSelectedItemPosition() : 0;
        if (volumeLabelField != null && !multiMode)
            volumeLabel = volumeLabelField.getText().toString();
        boolean helpShown = helpScroll != null
                && helpScroll.getVisibility() == View.VISIBLE;
        final int scrollY = mainScroll != null ? mainScroll.getScrollY() : 0;

        S.ar = !S.ar;
        getSharedPreferences("flasher", MODE_PRIVATE).edit()
                .putBoolean("arabic", S.ar).apply();
        buildUi();

        modeSpin.setSelection(modePos);
        schemeSpin.setSelection(schemePos);
        fsSpin.setSelection(fsPos);
        targetSpin.setSelection(targetPos);
        multiSchemeSpin.setSelection(mSchemePos);
        multiFsSpin.setSelection(mFsPos);
        multiTargetSpin.setSelection(mTargetPos);
        clusterSpin.setSelection(clusterPos);
        multiClusterSpin.setSelection(mClusterPos);
        quickBox.setChecked(quickOn);
        badBlocksBox.setChecked(badOn);
        renderEffective();
        renderMultiEffective();
        verifyBox.setChecked(verifyOn);
        hashBox.setChecked(hashOn);
        if (fileUri != null && fileName != null) {
            fileInfo.setText("💿 " + fileName + "\n" + S.size() + ": "
                    + fmtSize(fileSize));
            fileInfo.setTextColor(TEXT);
            renderDetected();
        }
        setMultiMode(multiMode); // also re-renders multi rows + sliders
        renderExisting();
        refreshDrives(); // keeps the selected drive and its probed capacity
        renderMultiTotal();
        if (FlashService.state.running || FlashService.state.finished)
            renderState(FlashService.state);
        if (helpShown) showHelp(true);
        if (scrollY > 0) {
            mainScroll.post(new Runnable() {
                @Override public void run() { mainScroll.scrollTo(0, scrollY); }
            });
        }
    }

    private EditText pinInput(String hint) {
        EditText e = new EditText(this);
        e.setHint(hint);
        e.setTextColor(TEXT);
        e.setHintTextColor(MUTED);
        e.setTextSize(16.5f);
        e.setGravity(Gravity.CENTER);
        e.setBackground(rounded(0xFF241236, 12));
        e.setPadding(dp(14), dp(12), dp(14), dp(12));
        e.setInputType(InputType.TYPE_CLASS_NUMBER
                | InputType.TYPE_NUMBER_VARIATION_PASSWORD);
        applyPinFilters(e, 6);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(8), 0, 0);
        e.setLayoutParams(lp);
        return e;
    }

    // Default PIN length for a newly added system only; changing one
    // system's length never touches the others.
    private int prefPinLenChoice() {
        try {
            int len = getSharedPreferences("flasher", MODE_PRIVATE)
                    .getInt("encrypt_pin_length", 4);
            return len == 6 ? 6 : 4;
        } catch (Exception e) {
            return 4;
        }
    }

    private void trimPinField(EditText e, int len) {
        String t = e.getText().toString();
        if (t.length() > len) e.setText(t.substring(0, len));
    }

    private void applyPinFilters(EditText e, int len) {
        // Digits only, hard length cap: nothing else can be typed or pasted.
        e.setKeyListener(DigitsKeyListener.getInstance("0123456789"));
        e.setFilters(new InputFilter[]{
                new InputFilter.LengthFilter(len),
                new InputFilter() {
                    @Override public CharSequence filter(CharSequence src, int start,
                            int end, android.text.Spanned dest, int dstart, int dend) {
                        for (int i = start; i < end; i++)
                            if (!Character.isDigit(src.charAt(i))) return "";
                        return null;
                    }
                }});
    }

    private Spinner addSpinner(LinearLayout parent, String label, String[] items) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        TextView l = text(label, 14, MUTED, false);
        l.setLayoutParams(new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        row.addView(l);
        Spinner sp = new Spinner(this);
        // Purple-on-black styling so the closed spinner text is actually
        // readable on the dark card (default black-on-dark looked missing).
        ArrayAdapter<String> ad = new ArrayAdapter<String>(this,
                android.R.layout.simple_spinner_item, items) {
            @Override public View getView(int pos, View convert, ViewGroup parent) {
                TextView t = (TextView) super.getView(pos, convert, parent);
                t.setTextColor(TEXT);
                t.setTextSize(13.5f);
                t.setPadding(dp(12), dp(10), dp(12), dp(10));
                return t;
            }
            @Override public View getDropDownView(int pos, View convert, ViewGroup parent) {
                TextView t = (TextView) super.getDropDownView(pos, convert, parent);
                t.setTextColor(TEXT);
                t.setTextSize(14.5f);
                t.setBackgroundColor(0xFF241536);
                t.setPadding(dp(14), dp(14), dp(14), dp(14));
                return t;
            }
        };
        ad.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        sp.setAdapter(ad);
        sp.setBackground(rounded(0xFF2A1B3D, 12));
        sp.setMinimumHeight(dp(52));
        sp.setLayoutParams(new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1.4f));
        row.addView(sp);
        parent.addView(row);
        return sp;
    }

    private void showHelp(boolean show) {
        mainScroll.setVisibility(show ? View.GONE : View.VISIBLE);
        helpScroll.setVisibility(show ? View.VISIBLE : View.GONE);
    }

    // ---------------- file picking + detection ----------------
    private void pickFile() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.setType("*/*");
        i.addCategory(Intent.CATEGORY_OPENABLE);
        startActivityForResult(i, REQ_FILE);
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (res != RESULT_OK || data == null) return;
        if (req == REQ_MULTI) { handleMultiPick(data); return; }
        if (req == REQ_DECRYPT_PICK) { handleDecryptPick(data); return; }
        if (req == REQ_DECRYPT_SAVE) { handleDecryptSave(data); return; }
        if (req != REQ_FILE) return;
        fileUri = data.getData();
        if (fileUri == null) return;
        try {
            getContentResolver().takePersistableUriPermission(fileUri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION);
        } catch (Exception ignored) { }
        fileName = null;
        fileSize = -1;
        Cursor c = getContentResolver().query(fileUri, null, null, null, null);
        if (c != null) {
            if (c.moveToFirst()) {
                int ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                int si = c.getColumnIndex(OpenableColumns.SIZE);
                if (ni >= 0) fileName = c.getString(ni);
                if (si >= 0 && !c.isNull(si)) fileSize = c.getLong(si);
            }
            c.close();
        }
        if (fileName == null) fileName = fileUri.getLastPathSegment();
        if (FlashService.state.canResume && FlashService.lastJob != null
                && FlashService.lastJob.uri != null
                && !FlashService.lastJob.uri.equals(fileUri)) {
            FlashService.clearResume(this);
            resumeBtn.setVisibility(View.GONE);
        }
        fileInfo.setText("💿 " + fileName + "\n" + S.size() + ": " + fmtSize(fileSize));
        fileInfo.setTextColor(TEXT);
        autoInfo.setText("…");
        final Uri uri = fileUri;
        final String name = fileName;
        final long size = fileSize;
        new Thread(new Runnable() {
            @Override public void run() {
                Iso9660.Source src = makeSource(uri, name, size);
                final Detector.Result r = Detector.detect(src);
                runOnUiThread(new Runnable() {
                    @Override public void run() {
                        detected = r;
                        renderDetected();
                    }
                });
            }
        }).start();
    }

    private Iso9660.Source makeSource(final Uri uri, final String name, final long size) {
        return new Iso9660.Source() {
            @Override public InputStream open() throws java.io.IOException {
                InputStream in = getContentResolver().openInputStream(uri);
                if (in == null) throw new java.io.IOException("cannot open file");
                return in;
            }
            @Override public long size() { return size; }
            @Override public String name() { return name; }
        };
    }

    private void renderDetected() {
        if (detected == null) return;
        StringBuilder sb = new StringBuilder();
        sb.append(S.autoSettings()).append("\n");
        sb.append(S.type()).append(": ").append(S.ar ? detected.osLabelAr : detected.osLabelEn);
        if (detected.compression != null)
            sb.append(" · ").append(detected.compression.toUpperCase())
              .append(" (").append(S.compressed()).append(")");
        sb.append("\n").append(S.mode()).append(": ")
          .append(Detector.MODE_WINDOWS.equals(detected.mode) ? S.modeWindows() : S.modeRaw());
        sb.append("\n").append(S.scheme()).append(": ").append(detected.scheme)
          .append(" · ").append(S.fs()).append(": ").append(detected.fs)
          .append(" · ").append(S.target()).append(": ").append(detected.target);
        String profile = S.ar ? detected.profileAr : detected.profileEn;
        if (profile != null && !profile.isEmpty())
            sb.append("\n🪪 ").append(profile);
        String note = S.ar ? detected.noteAr : detected.noteEn;
        if (note != null && !note.isEmpty()) sb.append("\n\n").append(note);
        autoInfo.setText(sb.toString());
        autoInfo.setTextColor(detected.unsupported ? AMBER : TEXT);
        if (hybridBox != null) {
            hybridBox.setVisibility(detected.isohybrid
                    ? View.VISIBLE : View.GONE);
            styleHybridButtons();
        }
        renderEffective();
    }

    // ---------------- USB drive handling ----------------
    private void refreshDrives() {
        List<UsbDevice> devices = new ArrayList<UsbDevice>();
        for (UsbDevice d : usbManager.getDeviceList().values())
            if (UsbMassStorage.isMassStorage(d)) devices.add(d);
        deviceChips.removeAllViews();
        if (devices.isEmpty()) {
            drive = null;
            driveCapacity = -1;
            driveInfo.setText(S.noDrive());
            driveInfo.setTextColor(MUTED);
            driveBar.setFraction(0, BLUE);
            return;
        }
        if (drive == null || !devices.contains(drive)) drive = devices.get(0);
        for (final UsbDevice d : devices) {
            Button chip = new Button(this);
            String label = d.getProductName() != null ? d.getProductName() : "USB";
            chip.setText((d == drive ? "● " : "○ ") + label);
            chip.setTextSize(11);
            chip.setTextColor(d == drive ? ACCENT : MUTED);
            chip.setBackground(rounded(0xFF2A1B3D, 10));
            normalizeButton(chip);
            chip.setPadding(dp(14), dp(8), dp(14), dp(8));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, dp(42));
            lp.setMargins(0, 0, 0, dp(8));
            lp.setMarginEnd(dp(8));
            chip.setLayoutParams(lp);
            chip.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    drive = d;
                    driveCapacity = -1;
                    refreshDrives();
                }
            });
            deviceChips.addView(chip);
        }
        if (!usbManager.hasPermission(drive)) {
            driveInfo.setText("🔌 " + deviceLabel(drive) + "\n" + S.grantUsb() + " ↓");
            driveInfo.setTextColor(AMBER);
            driveInfo.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { requestUsbPermission(); }
            });
            requestUsbPermission();
        } else {
            driveInfo.setOnClickListener(null);
            if (driveCapacity < 0 && !probing) probeDrive();
            else renderDrive();
        }
    }

    private String deviceLabel(UsbDevice d) {
        String p = d.getProductName();
        String m = d.getManufacturerName();
        String s = ((m == null ? "" : m + " ") + (p == null ? "USB" : p)).trim();
        return s.isEmpty() ? "USB" : s;
    }

    private void requestUsbPermission() {
        if (drive == null || usbManager.hasPermission(drive)) return;
        Intent i = new Intent(ACTION_USB_PERMISSION);
        i.setPackage(getPackageName());
        PendingIntent pi = PendingIntent.getBroadcast(this, 0, i,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_MUTABLE);
        usbManager.requestPermission(drive, pi);
    }

    private void probeDrive() {
        if (drive == null || probing) return;
        probing = true;
        final UsbDevice d = drive;
        new Thread(new Runnable() {
            @Override public void run() {
                String name = deviceLabel(d);
                long cap = -1;
                UsbMassStorage io = null;
                try {
                    io = UsbMassStorage.open(usbManager, d);
                    name = io.displayName();
                    cap = io.totalBlocks() * (long) io.blockSize();
                } catch (Exception ignored) {
                } finally {
                    if (io != null) io.close();
                }
                final String fn = name;
                final long fc = cap;
                runOnUiThread(new Runnable() {
                    @Override public void run() {
                        probing = false;
                        if (drive == d) {
                            driveName = fn;
                            driveCapacity = fc;
                            renderDrive();
                        }
                    }
                });
            }
        }).start();
    }

    private void renderDrive() {
        if (drive == null) return;
        String name = driveName != null ? driveName : deviceLabel(drive);
        if (driveCapacity > 0) {
            driveInfo.setText("🔌 " + name + " · " + S.driveReady() + " ✅\n"
                    + S.capacity() + ": " + fmtSize(driveCapacity));
            driveInfo.setTextColor(TEXT);
            float frac = fileSize > 0 ? (float) fileSize / driveCapacity : 0.15f;
            driveBar.setFraction(frac, frac > 1f ? 0xFFFF6B6B : BLUE);
        } else {
            driveInfo.setText("🔌 " + name + "\n" + S.t("جارٍ قراءة السعة… أو لا توجد بطاقة/وسائط",
                    "Reading capacity… or no media inserted"));
            driveInfo.setTextColor(AMBER);
            driveBar.setFraction(0.05f, AMBER);
        }
    }

    // ---------------- actions ----------------
    private FlashEngine.Options effectiveOptions() {
        FlashEngine.Options o = new FlashEngine.Options();
        o.mode = detected != null ? detected.mode : Detector.MODE_RAW;
        o.scheme = detected != null ? detected.scheme : "MBR";
        o.fs = detected != null ? detected.fs : "FAT32";
        o.target = detected != null ? detected.target : "UEFI+BIOS";
        if (modeSpin != null && modeSpin.getSelectedItemPosition() == 1)
            o.mode = Detector.MODE_RAW;
        if (modeSpin != null && modeSpin.getSelectedItemPosition() == 2)
            o.mode = Detector.MODE_WINDOWS;
        if (modeSpin != null && modeSpin.getSelectedItemPosition() == 3)
            o.mode = Detector.MODE_ISO;
        if ((modeSpin == null || modeSpin.getSelectedItemPosition() == 0)
                && detected != null && detected.isohybrid
                && hybridWriteMode == 0)
            o.mode = Detector.MODE_ISO;
        if (schemeSpin != null && schemeSpin.getSelectedItemPosition() == 1) o.scheme = "MBR";
        if (schemeSpin != null && schemeSpin.getSelectedItemPosition() == 2) o.scheme = "GPT";
        if (fsSpin != null && fsSpin.getSelectedItemPosition() == 1) o.fs = "FAT32";
        if (fsSpin != null && fsSpin.getSelectedItemPosition() == 2) o.fs = "exFAT";
        if (targetSpin != null) {
            int tp = targetSpin.getSelectedItemPosition();
            if (tp == 1) o.target = "UEFI+BIOS";
            else if (tp == 2) o.target = "UEFI";
            else if (tp == 3) o.target = "BIOS";
        }
        if (!"FAT32".equals(o.fs) && !"exFAT".equals(o.fs)) o.fs = "FAT32";
        if (!"GPT".equals(o.scheme)) o.scheme = "MBR";
        o.gpt = "GPT".equals(o.scheme);
        o.verify = verifyBox == null || verifyBox.isChecked();
        o.label = sanitizeLabel(volumeLabelField != null && !multiMode
                ? volumeLabelField.getText().toString() : volumeLabel);
        o.clusterKb = clusterKbOf(clusterSpin);
        o.quickFormat = quickBox == null || quickBox.isChecked();
        return o;
    }

    private void renderEffective() {
        if (effectiveInfo == null) return;
        FlashEngine.Options o = effectiveOptions();
        StringBuilder sb = new StringBuilder();
        sb.append(S.effective()).append(": ")
          .append(modeLabel(o.mode))
          .append(" · ").append(o.scheme)
          .append(" · ").append(o.fs)
          .append(" · ").append(o.target);
        if (Detector.MODE_RAW.equals(o.mode)) {
            sb.append("\n").append(S.t(
                    "DD يكتب الصورة كما هي، فتقسيمها وإقلاعها من الصورة نفسها.",
                    "DD writes the image as-is; its partitioning/boot come from the image."));
        } else if (Detector.MODE_ISO.equals(o.mode)) {
            sb.append("\n").append(S.hybridIsoDesc());
            if (detected != null && !detected.hasEfiBoot)
                sb.append("\n⚠️ ").append(S.t(
                        "لا ملف إقلاع EFI في الصورة؛ وضع ISO قد لا يقلع، وDD أضمن.",
                        "No EFI boot file in the image; ISO mode may not boot, DD is safer."));
        } else {
            if ("exFAT".equals(o.fs)) sb.append("\n⚠️ ").append(S.t(
                    "exFAT يقبل install.wim أكبر من 4GB، لكن كثير من أجهزة UEFI لا تقلع منه. FAT32 هو الأضمن للإقلاع.",
                    "exFAT fits install.wim over 4GB, but many UEFI firmwares cannot boot it. FAT32 boots most reliably."));
            if ("BIOS".equals(o.target) || "UEFI+BIOS".equals(o.target))
                sb.append("\n⚠️ ").append(S.t(
                        "وضع ويندوز هنا يقلع UEFI؛ BIOS القديم غير مضمون.",
                        "Windows mode here boots UEFI; legacy BIOS is not guaranteed."));
        }
        sb.append("\n").append(S.volumeLabel()).append(": ").append(o.label)
          .append(" · ").append(S.clusterSize()).append(": ")
          .append(o.clusterKb == 0 ? S.clusterAuto() : o.clusterKb + " KB")
          .append(" · ").append(o.quickFormat ? S.quickFormat()
                  : S.t("تهيئة كاملة", "Full format"));
        if (singlePersistHalfGb > 0)
            sb.append("\n").append(S.persistSize()).append(": ")
              .append(String.format(Locale.US, "%.1f GB",
                      singlePersistHalfGb / 2.0));
        effectiveInfo.setText(sb.toString());
    }

    private MultiEngine.Options effectiveMultiOptions() {
        MultiEngine.Options o = new MultiEngine.Options();
        if (multiSchemeSpin != null && multiSchemeSpin.getSelectedItemPosition() == 2)
            o.scheme = "GPT";
        if (multiFsSpin != null && multiFsSpin.getSelectedItemPosition() == 2)
            o.fs = "FAT32";
        if (multiTargetSpin != null) {
            int tp = multiTargetSpin.getSelectedItemPosition();
            if (tp == 2) o.target = "UEFI";
            else if (tp == 3) o.target = "BIOS";
        }
        o.clusterKb = clusterKbOf(multiClusterSpin);
        o.quickFormat = quickBox == null || quickBox.isChecked();
        return o;
    }

    private void renderMultiEffective() {
        if (multiEffectiveInfo == null) return;
        MultiEngine.Options o = effectiveMultiOptions();
        String target = "GPT".equals(o.scheme) ? "UEFI" : o.target;
        StringBuilder sb = new StringBuilder();
        sb.append(S.effective()).append(": Ventoy · ").append(o.scheme)
          .append(" · ").append(o.fs).append(" · ").append(target);
        if ("GPT".equals(o.scheme) && !"UEFI".equals(o.target))
            sb.append("\n⚠️ ").append(S.t(
                    "GPT هنا إقلاع UEFI فقط؛ للإقلاع BIOS اختر MBR.",
                    "GPT here boots UEFI only; choose MBR for BIOS boot."));
        if ("FAT32".equals(o.fs))
            sb.append("\n⚠️ ").append(S.t(
                    "FAT32: أي نظام أو حفظ 4GB فأكثر لا ينكتب، والإضافة بدون مسح لاحقًا تحتاج exFAT.",
                    "FAT32: systems/persistence of 4GB+ cannot be written, and later add-without-erase needs exFAT."));
        sb.append("\n").append(S.volumeLabel()).append(": Ventoy")
          .append(" · ").append(S.clusterSize()).append(": ")
          .append(o.clusterKb == 0 ? S.clusterAuto() : o.clusterKb + " KB")
          .append(" · ").append(o.quickFormat ? S.quickFormat()
                  : S.t("تهيئة كاملة", "Full format"));
        multiEffectiveInfo.setText(sb.toString());
    }

    private void confirmFlash() {
        final UsbDevice confirmedDrive = drive;
        final long confirmedCapacity = driveCapacity;
        if (FlashService.state.running) return;
        if (fileUri == null || drive == null) {
            Toast.makeText(this, S.needFileDrive(), Toast.LENGTH_LONG).show();
            return;
        }
        if (detected != null && detected.unsupported
                && modeSpin.getSelectedItemPosition() == 0) {
            Toast.makeText(this, S.ar ? detected.noteAr : detected.noteEn,
                    Toast.LENGTH_LONG).show();
            return;
        }
        if (!usbManager.hasPermission(drive)) {
            requestUsbPermission();
            return;
        }
        final FlashEngine.Options opt = effectiveOptions();
        final boolean withPersist = singlePersistHalfGb > 0;
        final boolean isoMode = Detector.MODE_ISO.equals(opt.mode);
        final boolean ventoyPersist = withPersist && !isoMode;
        if (withPersist && detected != null && detected.isohybrid
                && Detector.MODE_RAW.equals(opt.mode)) {
            Toast.makeText(this, S.t(
                    "وضع DD لا يقبل قسم حفظ؛ اختر وضع ISO (نسخ ملفات) أو صفّر حجم الحفظ.",
                    "DD mode has no persistence partition; choose ISO mode (file copy) or set persistence to 0."),
                    Toast.LENGTH_LONG).show();
            return;
        }
        if (isoMode && withPersist) {
            opt.persistenceBytes = singlePersistHalfGb * 512L * 1024 * 1024;
            if (detected != null) {
                opt.persistenceLabel = detected.persistenceLabel == null
                        || detected.persistenceLabel.isEmpty()
                        ? "casper-rw" : detected.persistenceLabel;
                opt.persistenceConf = detected.persistenceConf;
            }
        }
        if (withPersist && Detector.MODE_WINDOWS.equals(opt.mode)) {
            Toast.makeText(this, S.t(
                    "حجم الحفظ لا يعمل مع وضع ويندوز؛ صفّره أو اختر نظام لينكس.",
                    "Persistence does not work with Windows mode; set it to 0 or pick Linux."),
                    Toast.LENGTH_LONG).show();
            return;
        }
        StringBuilder msg = new StringBuilder();
        msg.append("🔌 ").append(driveName != null ? driveName : deviceLabel(drive));
        if (driveCapacity > 0) msg.append(" (").append(fmtSize(driveCapacity)).append(")");
        msg.append("\n💿 ").append(fileName).append(" (").append(fmtSize(fileSize)).append(")");
        msg.append("\n⚙️ ").append(S.mode()).append(": ")
           .append(modeLabel(opt.mode))
           .append(" · ").append(S.scheme()).append(": ").append(opt.scheme)
           .append(" · ").append(S.fs()).append(": ").append(opt.fs)
           .append(" · ").append(S.target()).append(": ").append(opt.target);
        msg.append("\n🏷️ ").append(S.volumeLabel()).append(": ")
           .append(ventoyPersist ? "Ventoy" : opt.label)
           .append(" · ").append(S.clusterSize()).append(": ")
           .append(opt.clusterKb == 0 ? S.clusterAuto() : opt.clusterKb + " KB")
           .append(" · ").append(opt.quickFormat ? S.quickFormat()
                   : S.t("تهيئة كاملة (تصفير، بطيئة)", "Full format (zeroing, slow)"));
        if (badBlocksBox != null && badBlocksBox.isChecked())
            msg.append("\n🔍 ").append(S.badBlocks());
        if (withPersist) {
            msg.append("\n💾 ").append(S.persistSize()).append(": ")
               .append(String.format(Locale.US, "%.1f GB",
                       singlePersistHalfGb / 2.0))
               .append("\n").append(isoMode ? S.t(
                       "قسم حفظ ext2 منفصل بعد قسم الملفات، ويُفعّل من إعدادات الإقلاع.",
                       "Separate ext2 persistence partition after the file partition, activated via boot config.")
                       : S.persistSingleNote());
            if (detected != null && !detected.persistenceSupported)
                msg.append("\n⚠️ ").append(S.t(
                        "حفظ هذا النظام غير مضمون؛ المضمون عائلتا Ubuntu وDebian/Kodachi.",
                        "Persistence for this OS is not guaranteed; Ubuntu & Debian/Kodachi families are."));
        }
        if (driveCapacity > 0 && fileSize
                + (withPersist ? singlePersistHalfGb * 512L * 1024 * 1024 : 0)
                > driveCapacity)
            msg.append("\n\n⚠️ ").append(S.tooBig());
        if (isoMode && detected != null && !detected.hasEfiBoot)
            msg.append("\n\n⚠️ ").append(S.t(
                    "لا ملف إقلاع EFI في الصورة؛ وضع ISO قد لا يقلع، وDD أضمن.",
                    "No EFI boot file in the image; ISO mode may not boot, DD is safer."));
        if (Detector.MODE_RAW.equals(opt.mode) && detected != null
                && "windows-iso".equals(detected.kind))
            msg.append("\n\n⚠️ ").append(S.t(
                    "اخترت Raw لويندوز: لن تقلع الفلاشة. وضع ويندوز UEFI هو الصحيح.",
                    "You chose Raw for Windows: it will not boot. Windows UEFI mode is the right one."));
        if (("BIOS".equals(opt.target) || "UEFI+BIOS".equals(opt.target))
                && Detector.MODE_WINDOWS.equals(opt.mode))
            msg.append("\n\n⚠️ ").append(S.t(
                    "وضع ويندوز هنا يقلع UEFI فقط، لا BIOS القديم.",
                    "Windows mode here boots UEFI only, not legacy BIOS."));
        if (Detector.MODE_WINDOWS.equals(opt.mode) && "exFAT".equals(opt.fs))
            msg.append("\n\n⚠️ ").append(S.t(
                    "اخترت exFAT لويندوز: يقبل الملفات الكبيرة، لكن كثير من أجهزة UEFI لا تقلع منه.",
                    "You chose exFAT for Windows: fits big files, but many UEFI firmwares cannot boot it."));
        new AlertDialog.Builder(this)
                .setTitle(S.confirmTitle())
                .setMessage(msg.toString())
                .setPositiveButton(S.confirmYes(), new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        FlashService.Job job = new FlashService.Job();
                        if (!bindConfirmedDrive(job, confirmedDrive, confirmedCapacity)) return;
                        job.uri = fileUri;
                        job.fileName = fileName;
                        job.fileSize = fileSize;
                        job.options = opt;
                        job.hashFirst = hashBox.isChecked();
                        job.checkBadBlocks = badBlocksBox != null
                                && badBlocksBox.isChecked();
                        job.formatOnly = false;
                        if (ventoyPersist) {
                            // One system + real persistence via Ventoy menu.
                            MultiEngine.Options mo = new MultiEngine.Options();
                            mo.scheme = opt.scheme;
                            mo.fs = fsSpin.getSelectedItemPosition() == 1
                                    ? "FAT32" : "exFAT";
                            mo.target = opt.target;
                            mo.clusterKb = opt.clusterKb;
                            mo.quickFormat = opt.quickFormat;
                            job.multiOptions = mo;
                            job.multiItems =
                                    new java.util.ArrayList<MultiEngine.Item>();
                            MultiEngine.Item item = new MultiEngine.Item();
                            item.src = makeSource(fileUri, fileName, fileSize);
                            item.fileName = fileName;
                            item.fileSize = fileSize;
                            item.persistenceBytes =
                                    singlePersistHalfGb * 512L * 1024 * 1024;
                            item.target = opt.target;
                            if (detected != null) {
                                item.persistenceLabel = detected.persistenceLabel;
                                item.persistenceConf = detected.persistenceConf;
                            }
                            job.multiItems.add(item);
                        }
                        startFlashService(job);
                    }
                })
                .setNegativeButton(S.cancel(), null)
                .show();
    }

    private void confirmResume() {
        final UsbDevice confirmedDrive = drive;
        final long confirmedCapacity = driveCapacity;
        if (FlashService.state.running) return;
        final FlashService.Job job = FlashService.lastJob;
        if (job == null || job.uri == null) return;
        if (drive == null) {
            Toast.makeText(this, S.noDrive(), Toast.LENGTH_LONG).show();
            return;
        }
        if (!usbManager.hasPermission(drive)) {
            requestUsbPermission();
            return;
        }
        String msg = "💿 " + job.fileName + "\n🔌 "
                + (driveName != null ? driveName : deviceLabel(drive))
                + "\n" + S.resumeHint(FlashService.state.resumeBytes);
        new AlertDialog.Builder(this)
                .setTitle(S.resumeBtn())
                .setMessage(msg)
                .setPositiveButton(S.resumeBtn(), new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        if (!bindConfirmedDrive(job, confirmedDrive, confirmedCapacity)) return;
                        job.resumeBytes = FlashService.state.resumeBytes;
                        job.hashFirst = false;
                        job.formatOnly = false;
                        startFlashService(job);
                    }
                })
                .setNegativeButton(S.cancel(), null)
                .show();
    }

    private void confirmRestore() {
        final UsbDevice confirmedDrive = drive;
        final long confirmedCapacity = driveCapacity;
        if (FlashService.state.running) return;
        if (drive == null) {
            Toast.makeText(this, S.noDrive(), Toast.LENGTH_LONG).show();
            return;
        }
        if (!usbManager.hasPermission(drive)) {
            requestUsbPermission();
            return;
        }
        final String[] choices = {S.fat32Desc(), S.exfatDesc()};
        new AlertDialog.Builder(this)
                .setTitle(S.chooseFs())
                .setItems(choices, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, final int which) {
                        String msg = "🔌 " + (driveName != null ? driveName : deviceLabel(drive))
                                + (driveCapacity > 0 ? " (" + fmtSize(driveCapacity) + ")" : "")
                                + "\n" + choices[which];
                        new AlertDialog.Builder(MainActivity.this)
                                .setTitle(S.confirmTitle())
                                .setMessage(msg)
                                .setPositiveButton(S.confirmFormatYes(),
                                        new DialogInterface.OnClickListener() {
                                            @Override public void onClick(DialogInterface dd, int w) {
                                                FlashService.Job job = new FlashService.Job();
                                                if (!bindConfirmedDrive(job, confirmedDrive, confirmedCapacity)) return;
                                                job.formatOnly = true;
                                                job.options.fs = which == 0 ? "FAT32" : "exFAT";
                                                FlashEngine.Options eff = effectiveOptions();
                                                job.options.scheme = eff.scheme;
                                                job.options.gpt = eff.gpt;
                                                job.options.target = eff.target;
                                                job.options.label = eff.label;
                                                job.options.clusterKb = multiMode
                                                        ? clusterKbOf(multiClusterSpin)
                                                        : eff.clusterKb;
                                                job.options.quickFormat = eff.quickFormat;
                                                job.checkBadBlocks = badBlocksBox != null
                                                        && badBlocksBox.isChecked();
                                                startFlashService(job);
                                            }
                                        })
                                .setNegativeButton(S.cancel(), null)
                                .show();
                    }
                })
                .setNegativeButton(S.cancel(), null)
                .show();
    }

    private void renderState(FlashService.State s) {
        synchronized (s) {
            applyKeepScreenOn(s.running);
            if (!s.running && !s.finished) return;
            progressCard.setVisibility(View.VISIBLE);
            float pct = s.total > 0 ? s.done * 100f / s.total : 0;
            String center = s.total > 0 ? String.format(Locale.US, "%.0f%%", pct)
                    : fmtSize(s.done);
            gauge.setColor(s.error != null ? 0xFFFF6B6B
                    : s.phase.equals("verify") ? PURPLE
                    : s.phase.equals("done") ? ACCENT : BLUE);
            gauge.setPercent(pct, center, S.phase(s.phase));
            StringBuilder sb = new StringBuilder();
            if (s.finished && s.error == null) {
                sb.append(s.formatOnly ? S.doneFormat() : S.doneOk());
                gauge.setPercent(100, "100%", "✅");
            } else if (s.finished && "cancelled".equals(s.error)) {
                sb.append(S.cancelled());
            } else if (s.finished) {
                sb.append(S.failed()).append(s.error);
            } else {
                sb.append(S.phase(s.phase));
                if (s.currentFile != null && !s.currentFile.isEmpty())
                    sb.append("  💿 ").append(s.currentFile);
                if (s.total > 0)
                    sb.append("  ").append(fmtSize(s.done)).append(" / ").append(fmtSize(s.total));
                if (s.speedBps > 0)
                    sb.append("\n").append(S.speed()).append(": ")
                      .append(fmtSize((long) s.speedBps)).append("/s");
                if (s.etaSec >= 0)
                    sb.append(" · ").append(S.remaining()).append(": ").append(fmtEta(s.etaSec));
            }
            if ("interrupted".equals(s.phase) && s.canResume)
                sb.append(S.resumeHint(s.resumeBytes));
            progressInfo.setText(sb.toString());
            resumeBtn.setVisibility(s.finished && s.canResume && !s.running
                    ? View.VISIBLE : View.GONE);
            cancelBtn.setVisibility(s.running ? View.VISIBLE : View.GONE);
            if (closeBtn != null)
                closeBtn.setVisibility(s.running ? View.GONE : View.VISIBLE);
            if (s.hash != null) hashInfo.setText(S.hashIs() + "\n" + s.hash);
            flashBtn.setEnabled(!s.running);
            if (startMultiBtn != null) startMultiBtn.setEnabled(!s.running
                    && !multiItems.isEmpty());
        }
    }


    // ---------------- multi-boot UI ----------------
    private void setMultiMode(boolean multi) {
        multiMode = multi;
        singleBootBox.setVisibility(multi ? View.GONE : View.VISIBLE);
        multiBootBox.setVisibility(multi ? View.VISIBLE : View.GONE);
        singlePersistBox.setVisibility(multi ? View.GONE : View.VISIBLE);
        singleSchemeRow.setVisibility(multi ? View.GONE : View.VISIBLE);
        multiSchemeRow.setVisibility(multi ? View.VISIBLE : View.GONE);
        singleFsRow.setVisibility(multi ? View.GONE : View.VISIBLE);
        multiFsRow.setVisibility(multi ? View.VISIBLE : View.GONE);
        singleModeBox.setVisibility(multi ? View.GONE : View.VISIBLE);
        multiEffectiveInfo.setVisibility(multi ? View.VISIBLE : View.GONE);
        multiSystemsCard.setVisibility(multi ? View.VISIBLE : View.GONE);
        flashBtn.setVisibility(multi ? View.GONE : View.VISIBLE);
        startMultiBtn.setVisibility(multi ? View.VISIBLE : View.GONE);
        addExistingBtn.setVisibility(multi ? View.VISIBLE : View.GONE);
        if (volumeLabelField != null) {
            updatingLabelField = true;
            volumeLabelField.setText(multi ? "Ventoy" : volumeLabel);
            volumeLabelField.setEnabled(!multi);
            updatingLabelField = false;
            volumeNote.setText(multi ? S.volumeLabelMultiNote() : "");
        }
        singleTab.setBackground(rounded(multi ? 0xFF2A1B3D : ACCENT, 14));
        singleTab.setTextColor(multi ? TEXT : 0xFF1A052E);
        multiTab.setBackground(rounded(multi ? ACCENT : 0xFF2A1B3D, 14));
        multiTab.setTextColor(multi ? 0xFF1A052E : TEXT);
        if (multi) renderMulti();
    }

    private void pickMultiFiles() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.setType("*/*");
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        startActivityForResult(i, REQ_MULTI);
    }

    private void handleMultiPick(Intent data) {
        java.util.List<Uri> uris = new java.util.ArrayList<Uri>();
        ClipData clip = data.getClipData();
        if (clip != null) {
            for (int i = 0; i < clip.getItemCount(); i++) uris.add(clip.getItemAt(i).getUri());
        } else if (data.getData() != null) {
            uris.add(data.getData());
        }
        for (final Uri uri : uris) {
            try {
                getContentResolver().takePersistableUriPermission(uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (Exception ignored) { }
            final MultiUiItem item = new MultiUiItem();
            item.pinLen = prefPinLenChoice();
            item.uri = uri;
            Cursor c = getContentResolver().query(uri, null, null, null, null);
            if (c != null) {
                if (c.moveToFirst()) {
                    int ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                    int si = c.getColumnIndex(OpenableColumns.SIZE);
                    if (ni >= 0) item.name = c.getString(ni);
                    if (si >= 0 && !c.isNull(si)) item.size = c.getLong(si);
                }
                c.close();
            }
            if (item.name == null) item.name = uri.getLastPathSegment();
            multiItems.add(item);
            new Thread(new Runnable() {
                @Override public void run() {
                    final Detector.Result r = Detector.detect(
                            makeSource(item.uri, item.name, item.size));
                    runOnUiThread(new Runnable() {
                        @Override public void run() {
                            item.detected = r;
                            if (r.persistenceSupported && item.persistHalfGb == 0)
                                item.persistHalfGb = 4; // smart default 2GB
                            renderMulti();
                        }
                    });
                }
            }).start();
        }
        renderMulti();
    }

    private long multiTotalBytes() {
        long total = 64L * 1024 * 1024; // Ventoy EFI + core + slack
        for (MultiUiItem it : multiItems)
            total += Math.max(0, it.size) + it.persistHalfGb * 512L * 1024 * 1024;
        return total;
    }

    private void smartDistribute() {
        long images = 0;
        int eligible = 0;
        for (MultiUiItem it : multiItems) {
            images += Math.max(0, it.size);
            if (it.detected == null || it.detected.persistenceSupported) eligible++;
        }
        long free = driveCapacity > 0
                ? driveCapacity - images - 64L * 1024 * 1024 : eligible * 4L * 1024 * 1024 * 1024;
        long per = eligible > 0 ? free / (eligible * 2) : 0;
        int halfGb = (int) Math.max(0, Math.min(8, per / (512L * 1024 * 1024)));
        for (MultiUiItem it : multiItems) {
            boolean ok = it.detected == null || it.detected.persistenceSupported;
            it.persistHalfGb = ok ? halfGb : 0;
        }
        renderMulti();
    }


    // ---------- per-system settings helpers ----------
    private String itemTarget(MultiUiItem it) {
        if (it.targetPos == 1) return "UEFI+BIOS";
        if (it.targetPos == 2) return "UEFI";
        if (it.targetPos == 3) return "BIOS";
        return it.detected != null && it.detected.target != null
                ? it.detected.target : "UEFI+BIOS";
    }

    private String globalMultiTarget() {
        MultiEngine.Options o = effectiveMultiOptions();
        return "GPT".equals(o.scheme) ? "UEFI" : o.target;
    }

    private String itemSummary(MultiUiItem it) {
        return S.systemSettings() + " · " + itemTarget(it)
                + " · 💾 " + String.format(Locale.US, "%.1f", it.persistHalfGb / 2.0)
                + " GB · " + (it.encrypt
                        ? "🔐 " + S.digits(it.pinLen) : S.noEncrypt())
                + (it.expanded ? "  ▴" : "  ▾");
    }

    /** Conflict of this system vs the drive-wide settings, or "" if none. */
    private String itemConflict(MultiUiItem it) {
        StringBuilder sb = new StringBuilder();
        String want = itemTarget(it);
        String global = globalMultiTarget();
        MultiEngine.Options o = effectiveMultiOptions();
        if ("BIOS".equals(want) && "UEFI".equals(global))
            sb.append("\n⚠️ ").append(S.t(
                    "اخترت BIOS لهذا النظام لكن إعدادات الفلاشة تقلع UEFI فقط"
                    + ("GPT".equals(o.scheme) ? " (GPT)" : "")
                    + " — غيّر إقلاع الفلاشة إلى UEFI+BIOS وMBR أو غيّر هذا النظام.",
                    "You chose BIOS for this system but the drive boots UEFI only"
                    + ("GPT".equals(o.scheme) ? " (GPT)" : "")
                    + " — set drive boot to UEFI+BIOS with MBR, or change this system."));
        else if ("UEFI".equals(want) && "BIOS".equals(global))
            sb.append("\n⚠️ ").append(S.t(
                    "اخترت UEFI لهذا النظام لكن إعدادات الفلاشة تقلع BIOS فقط — غيّر إقلاع الفلاشة أو هذا النظام.",
                    "You chose UEFI for this system but the drive boots BIOS only — change the drive boot or this system."));
        else if ("UEFI+BIOS".equals(want) && !"UEFI+BIOS".equals(global))
            sb.append("\n⚠️ ").append(S.t(
                    "اخترت UEFI+BIOS لهذا النظام لكن الفلاشة تقلع " + global
                    + " فقط، فيعمل بهذا الوضع وحده.",
                    "You chose UEFI+BIOS for this system but the drive boots "
                    + global + " only, so only that mode will work."));
        if (it.detected != null && "windows-iso".equals(it.detected.kind)
                && "BIOS".equals(want))
            sb.append("\n⚠️ ").append(S.t(
                    "ويندوز هنا يقلع UEFI؛ BIOS القديم غير مضمون لهذا النظام.",
                    "Windows here boots UEFI; legacy BIOS is not guaranteed for this system."));
        if ("FAT32".equals(o.fs) && (it.size >= 0xFFFFFFFFL
                || it.persistHalfGb * 512L * 1024 * 1024 >= 0xFFFFFFFFL))
            sb.append("\n⚠️ ").append(S.t(
                    "إعدادات الفلاشة FAT32 لا تقبل هذا النظام أو حفظه 4GB فأكثر — اختر exFAT للفلاشة أو صغّر حفظ هذا النظام.",
                    "Drive file system FAT32 cannot hold this system/persistence of 4GB+ — choose exFAT for the drive or shrink this system's persistence."));
        if (it.encrypt && it.persistHalfGb == 0)
            sb.append("\n⚠️ ").append(S.t(
                    "التشفير مفعّل لهذا النظام لكن مساحة حفظه صفر — كبّر الحفظ فوق الصفر أو أوقف تشفيره.",
                    "Encryption is on for this system but its persistence is zero — raise persistence above zero or turn its encryption off."));
        if (it.persistHalfGb > 0 && it.detected != null
                && !it.detected.persistenceSupported)
            sb.append("\n⚠️ ").append(S.t(
                    "مساحة الحفظ مضمونة لعائلتي Ubuntu وDebian/Kodachi فقط؛ هذا النظام قد لا يحفظ.",
                    "Persistence is assured only for Ubuntu and Debian/Kodachi families; this system may not save."));
        return sb.length() == 0 ? "" : sb.substring(1);
    }

    private void refreshItemCard(MultiUiItem it, Button summary, TextView warn) {
        if (summary != null) summary.setText(itemSummary(it));
        if (warn != null) {
            String c = itemConflict(it);
            warn.setText(c);
            warn.setVisibility(c.isEmpty() ? View.GONE : View.VISIBLE);
        }
    }

    private void stylePinLenBtn(Button b, boolean selected) {
        b.setBackground(rounded(selected ? ACCENT : 0xFF2A1B3D, 14));
        b.setTextColor(selected ? 0xFF1A052E : TEXT);
    }

    private void renderMulti() {
        if (multiList == null) return;
        multiList.removeAllViews();
        for (final MultiUiItem it : multiItems) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.VERTICAL);
            row.setBackground(rounded(0xFF241536, 14));
            row.setPadding(dp(12), dp(10), dp(12), dp(10));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.setMargins(0, 0, 0, dp(10));
            row.setLayoutParams(lp);
            LinearLayout head = new LinearLayout(this);
            head.setOrientation(LinearLayout.HORIZONTAL);
            head.setGravity(Gravity.CENTER_VERTICAL);
            String label = it.detected != null
                    ? (S.ar ? it.detected.osLabelAr : it.detected.osLabelEn) : "…";
            TextView title = text("💿 " + it.name + "\n" + label + " · " + fmtSize(it.size),
                    15, TEXT, true);
            title.setLayoutParams(new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            head.addView(title);
            Button del = new Button(this);
            del.setText("✕");
            del.setTextColor(0xFFFF9B9B);
            del.setBackground(rounded(0xFF2A1030, 10));
            normalizeButton(del);
            del.setPadding(0, 0, 0, 0);
            LinearLayout.LayoutParams delLp = new LinearLayout.LayoutParams(dp(42), dp(42));
            delLp.setMarginStart(dp(10));
            del.setLayoutParams(delLp);
            del.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    multiItems.remove(it);
                    renderMulti();
                }
            });
            head.addView(del);
            row.addView(head);
            if (it.detected != null) {
                String profile = S.ar ? it.detected.profileAr : it.detected.profileEn;
                if (profile != null && !profile.isEmpty())
                    row.addView(text("🪪 " + profile, 13, MUTED, false));
                // Per-system suggested partitioning/boot (Windows != Linux),
                // so Ali sees why each system differs inside the multi list.
                row.addView(text("⚙️ " + S.scheme() + ": " + it.detected.scheme
                        + " · " + S.fs() + ": " + it.detected.fs
                        + " · " + S.target() + ": " + it.detected.target,
                        13, MUTED, false));
            }
            // Per-system settings, independent for THIS card only.
            final TextView warn = text("", 13, AMBER, false);
            warn.setPadding(0, dp(8), 0, dp(2));
            final Button summaryBtn = bigButton(itemSummary(it), 0xFF3B2160, ACCENT);
            summaryBtn.setTextSize(12.5f);
            row.addView(summaryBtn);
            final LinearLayout settingsBox = new LinearLayout(this);
            settingsBox.setOrientation(LinearLayout.VERTICAL);
            settingsBox.setVisibility(it.expanded ? View.VISIBLE : View.GONE);
            row.addView(settingsBox);
            summaryBtn.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    it.expanded = !it.expanded;
                    settingsBox.setVisibility(it.expanded ? View.VISIBLE : View.GONE);
                    refreshItemCard(it, summaryBtn, warn);
                }
            });
            Spinner itemTarget = addSpinner(settingsBox, S.target(),
                    new String[]{S.auto(), "UEFI+BIOS", "UEFI", "BIOS"});
            itemTarget.setSelection(it.targetPos);
            itemTarget.setOnItemSelectedListener(
                    new AdapterView.OnItemSelectedListener() {
                @Override public void onItemSelected(AdapterView<?> p, View v,
                        int i, long id) {
                    it.targetPos = i;
                    refreshItemCard(it, summaryBtn, warn);
                }
                @Override public void onNothingSelected(AdapterView<?> p) { }
            });
            final TextView persistLabel = text(
                    S.persistenceFor(String.format(Locale.US, "%.1f", it.persistHalfGb / 2.0)),
                    14, ACCENT, true);
            persistLabel.setPadding(0, dp(10), 0, dp(2));
            settingsBox.addView(persistLabel);
            SeekBar seek = new SeekBar(this);
            seek.setPadding(dp(10), dp(8), dp(10), dp(8));
            seek.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
            seek.setMax(32); // 0..16 GB in 0.5 GB steps
            seek.setProgress(it.persistHalfGb);
            seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                @Override public void onProgressChanged(SeekBar sb, int progress, boolean user) {
                    it.persistHalfGb = progress;
                    persistLabel.setText(S.persistenceFor(
                            String.format(Locale.US, "%.1f", progress / 2.0)));
                    renderMultiTotal();
                    refreshItemCard(it, summaryBtn, warn);
                }
                @Override public void onStartTrackingTouch(SeekBar sb) { }
                @Override public void onStopTrackingTouch(SeekBar sb) { }
            });
            settingsBox.addView(seek);
            // Encryption for THIS system only, with its own PIN + length.
            final CheckBox itemEncrypt = new CheckBox(this);
            itemEncrypt.setText(S.encryptPersistence());
            itemEncrypt.setTextColor(TEXT);
            normalizeCheckBox(itemEncrypt);
            itemEncrypt.setTextSize(13.5f);
            itemEncrypt.setChecked(it.encrypt);
            settingsBox.addView(itemEncrypt);
            final LinearLayout pinBox = new LinearLayout(this);
            pinBox.setOrientation(LinearLayout.VERTICAL);
            pinBox.setVisibility(it.encrypt ? View.VISIBLE : View.GONE);
            settingsBox.addView(pinBox);
            LinearLayout pinLenRow = new LinearLayout(this);
            pinLenRow.setOrientation(LinearLayout.HORIZONTAL);
            pinLenRow.setGravity(Gravity.CENTER_VERTICAL);
            TextView pinLenLabel = text(S.pinLength() + ":", 15, TEXT, true);
            pinLenLabel.setLayoutParams(new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            pinLenRow.addView(pinLenLabel);
            final Button len4 = bigButton(S.digits(4), ACCENT, 0xFF1A052E);
            len4.setTextSize(12.5f);
            LinearLayout.LayoutParams l4 = new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            l4.setMargins(0, dp(6), 0, dp(6));
            len4.setLayoutParams(l4);
            final Button len6 = bigButton(S.digits(6), 0xFF2A1B3D, TEXT);
            len6.setTextSize(12.5f);
            LinearLayout.LayoutParams l6 = new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            l6.setMargins(0, dp(6), 0, dp(6));
            l6.setMarginStart(dp(10));
            len6.setLayoutParams(l6);
            pinLenRow.addView(len4);
            pinLenRow.addView(len6);
            pinBox.addView(pinLenRow);
            final EditText pinField = pinInput(S.enterPin());
            final EditText pinConfirmField = pinInput(S.confirmPin());
            pinBox.addView(pinField);
            pinBox.addView(pinConfirmField);
            TextView pinWarn = text("⚠️ " + S.pinWarn(), 13, AMBER, false);
            pinWarn.setPadding(0, dp(8), 0, dp(2));
            pinBox.addView(pinWarn);
            pinField.setHint(S.enterPin() + " (" + S.digits(it.pinLen) + ")");
            pinConfirmField.setHint(S.confirmPin() + " (" + S.digits(it.pinLen) + ")");
            applyPinFilters(pinField, it.pinLen);
            applyPinFilters(pinConfirmField, it.pinLen);
            pinField.setText(it.pin);
            pinConfirmField.setText(it.pinConfirm);
            stylePinLenBtn(len4, it.pinLen == 4);
            stylePinLenBtn(len6, it.pinLen == 6);
            pinField.addTextChangedListener(new TextWatcher() {
                @Override public void afterTextChanged(Editable e) {
                    it.pin = e.toString();
                }
                @Override public void beforeTextChanged(CharSequence s, int st, int c, int af) { }
                @Override public void onTextChanged(CharSequence s, int st, int b, int c) { }
            });
            pinConfirmField.addTextChangedListener(new TextWatcher() {
                @Override public void afterTextChanged(Editable e) {
                    it.pinConfirm = e.toString();
                }
                @Override public void beforeTextChanged(CharSequence s, int st, int c, int af) { }
                @Override public void onTextChanged(CharSequence s, int st, int b, int c) { }
            });
            View.OnClickListener lenListener = new View.OnClickListener() {
                @Override public void onClick(View v) {
                    it.pinLen = v == len6 ? 6 : 4;
                    // Remembered only as the default for the NEXT added
                    // system; other cards keep their own length.
                    getSharedPreferences("flasher", MODE_PRIVATE).edit()
                            .putInt("encrypt_pin_length", it.pinLen).apply();
                    stylePinLenBtn(len4, it.pinLen == 4);
                    stylePinLenBtn(len6, it.pinLen == 6);
                    pinField.setHint(S.enterPin() + " (" + S.digits(it.pinLen) + ")");
                    pinConfirmField.setHint(S.confirmPin()
                            + " (" + S.digits(it.pinLen) + ")");
                    applyPinFilters(pinField, it.pinLen);
                    applyPinFilters(pinConfirmField, it.pinLen);
                    trimPinField(pinField, it.pinLen);
                    trimPinField(pinConfirmField, it.pinLen);
                    refreshItemCard(it, summaryBtn, warn);
                }
            };
            len4.setOnClickListener(lenListener);
            len6.setOnClickListener(lenListener);
            itemEncrypt.setOnCheckedChangeListener(
                    new CompoundButton.OnCheckedChangeListener() {
                @Override public void onCheckedChanged(CompoundButton b, boolean on) {
                    it.encrypt = on;
                    pinBox.setVisibility(on ? View.VISIBLE : View.GONE);
                    refreshItemCard(it, summaryBtn, warn);
                    if (on) pinField.requestFocus();
                }
            });
            row.addView(warn);
            refreshItemCard(it, summaryBtn, warn);
            multiList.addView(row);
        }
        renderMultiTotal();
    }

    private void renderMultiTotal() {
        if (multiBar == null || multiTotal == null) return;
        long total = multiTotalBytes();
        long cap = driveCapacity > 0 ? driveCapacity : total;
        float frac = cap > 0 ? (float) total / cap : 0;
        multiBar.setFraction(Math.min(1f, frac), frac > 1f ? 0xFFFF6B6B : ACCENT);
        multiTotal.setText(S.totalOf(fmtSize(total),
                driveCapacity > 0 ? fmtSize(driveCapacity) : "—")
                + (frac > 1f ? "  ⚠️" : ""));
        multiTotal.setTextColor(frac > 1f ? 0xFFFF9B9B : TEXT);
        if (startMultiBtn != null)
            startMultiBtn.setEnabled(!multiItems.isEmpty() && frac <= 1f
                    && !FlashService.state.running);
        if (addExistingBtn != null)
            addExistingBtn.setEnabled(!multiItems.isEmpty()
                    && !FlashService.state.running
                    && (existing == null || !existing.isVentoy
                        || multiTotalBytes() - 64L * 1024 * 1024 <= existing.freeBytes));
    }

    private void confirmMulti() { confirmMulti(false); }
    private void confirmMultiAdd() { confirmMulti(true); }
    private void confirmMulti(final boolean addNoErase) {
        final UsbDevice confirmedDrive = drive;
        final long confirmedCapacity = driveCapacity;
        if (FlashService.state.running) return;
        if (multiItems.isEmpty() || drive == null) {
            Toast.makeText(this, S.needFileDrive(), Toast.LENGTH_LONG).show();
            return;
        }
        if (!addNoErase && driveCapacity > 0 && multiTotalBytes() > driveCapacity) {
            Toast.makeText(this, S.tooBig(), Toast.LENGTH_LONG).show();
            return;
        }
        if (addNoErase && existing != null && existing.isVentoy
                && multiTotalBytes() - 64L * 1024 * 1024 > existing.freeBytes) {
            Toast.makeText(this, S.tooBig(), Toast.LENGTH_LONG).show();
            return;
        }
        if (!usbManager.hasPermission(drive)) {
            requestUsbPermission();
            return;
        }
        // Each encrypted system is validated with ITS OWN PIN/length.
        for (MultiUiItem it : multiItems) {
            if (!it.encrypt) continue;
            String problem = null;
            if (it.persistHalfGb == 0)
                problem = S.t("التشفير يحتاج مساحة حفظ أكبر من صفر لهذا النظام",
                        "Encryption needs persistence above zero for this system");
            else if (it.pin.length() != it.pinLen || !it.pin.matches("\\d+"))
                problem = S.enterPin() + " (" + S.digits(it.pinLen) + ")";
            else if (!it.pin.equals(it.pinConfirm))
                problem = S.t("الرقمان غير متطابقين، أعد إدخالهما",
                        "PINs do not match, enter them again");
            if (problem != null) {
                it.expanded = true;
                renderMulti();
                Toast.makeText(this, it.name + ": " + problem,
                        Toast.LENGTH_LONG).show();
                return;
            }
        }
        final MultiEngine.Options multiOpt = effectiveMultiOptions();
        if (!addNoErase && "FAT32".equals(multiOpt.fs)) {
            for (MultiUiItem it : multiItems) {
                if (it.size >= 0xFFFFFFFFL
                        || it.persistHalfGb * 512L * 1024 * 1024 >= 0xFFFFFFFFL) {
                    Toast.makeText(this, S.t(
                            "FAT32 لا يقبل نظامًا أو حفظًا 4GB فأكثر: " + it.name
                            + " — اختر exFAT أو صغّر الحفظ",
                            "FAT32 cannot hold a system/persistence of 4GB+: " + it.name
                            + " — choose exFAT or shrink persistence"),
                            Toast.LENGTH_LONG).show();
                    return;
                }
            }
        }
        StringBuilder msg = new StringBuilder();
        msg.append("🔌 ").append(driveName != null ? driveName : deviceLabel(drive));
        if (driveCapacity > 0) msg.append(" (").append(fmtSize(driveCapacity)).append(")");
        if (!addNoErase) {
            String effTarget = "GPT".equals(multiOpt.scheme) ? "UEFI" : multiOpt.target;
            msg.append("\n💾 ").append(S.driveSettings())
               .append("\n⚙️ Ventoy · ").append(S.scheme()).append(": ")
               .append(multiOpt.scheme).append(" · ").append(S.fs()).append(": ")
               .append(multiOpt.fs).append(" · ").append(S.target()).append(": ")
               .append(effTarget);
            if ("GPT".equals(multiOpt.scheme) && !"UEFI".equals(multiOpt.target))
                msg.append("\n⚠️ ").append(S.t(
                        "GPT إقلاع UEFI فقط؛ BIOS يحتاج MBR.",
                        "GPT boots UEFI only; BIOS needs MBR."));
            msg.append("\n🏷️ ").append(S.volumeLabel()).append(": Ventoy")
               .append(" · ").append(S.clusterSize()).append(": ")
               .append(multiOpt.clusterKb == 0 ? S.clusterAuto()
                       : multiOpt.clusterKb + " KB")
               .append(" · ").append(multiOpt.quickFormat ? S.quickFormat()
                       : S.t("تهيئة كاملة (تصفير، بطيئة)",
                               "Full format (zeroing, slow)"));
            if (badBlocksBox != null && badBlocksBox.isChecked())
                msg.append("\n🔍 ").append(S.badBlocks());
        }
        boolean anyEncrypt = false;
        for (MultiUiItem it : multiItems) {
            msg.append("\n💿 ").append(it.name).append(" ").append(fmtSize(it.size))
               .append(" · ").append(S.target()).append(": ").append(itemTarget(it));
            if (it.persistHalfGb > 0)
                msg.append(" + ").append(S.persistenceFor(
                        String.format(Locale.US, "%.1f", it.persistHalfGb / 2.0)));
            if (it.encrypt) {
                anyEncrypt = true;
                msg.append(" · 🔐 ").append(S.digits(it.pinLen));
            }
            String conflict = itemConflict(it);
            if (!conflict.isEmpty()) msg.append("\n").append(conflict);
        }
        if (anyEncrypt)
            msg.append("\n\n🔐 ").append(S.pinWarn());
        if (addNoErase) msg.append("\n\n").append(S.t(
                "الأنظمة الموجودة تبقى كما هي، والجديد ينكتب بالمساحة الحرة فقط.",
                "Existing systems stay untouched; new ones use free space only."));
        new AlertDialog.Builder(this)
                .setTitle(addNoErase ? S.confirmAddTitle() : S.confirmTitle())
                .setMessage(msg.toString())
                .setPositiveButton(addNoErase ? S.confirmAddYes() : S.confirmYes(),
                        new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        FlashService.Job job = new FlashService.Job();
                        if (!bindConfirmedDrive(job, confirmedDrive, confirmedCapacity)) return;
                        job.checkBadBlocks = badBlocksBox != null
                                && badBlocksBox.isChecked();
                        job.addToExisting = addNoErase;
                        job.multiOptions = multiOpt;
                        job.multiItems = new java.util.ArrayList<MultiEngine.Item>();
                        for (MultiUiItem ui : multiItems) {
                            MultiEngine.Item item = new MultiEngine.Item();
                            item.src = makeSource(ui.uri, ui.name, ui.size);
                            item.fileName = ui.name;
                            item.fileSize = ui.size;
                            item.persistenceBytes =
                                    ui.persistHalfGb * 512L * 1024 * 1024;
                            item.encryptPersistence = ui.encrypt
                                    && item.persistenceBytes > 0;
                            item.pin = ui.encrypt
                                    ? ui.pin.toCharArray() : new char[0];
                            item.target = ui.targetPos == 2 ? "UEFI"
                                    : ui.targetPos == 3 ? "BIOS"
                                    : ui.targetPos == 1 ? "UEFI+BIOS"
                                    : (ui.detected != null ? ui.detected.target : null);
                            if (ui.detected != null) {
                                item.persistenceLabel = ui.detected.persistenceLabel;
                                item.persistenceConf = ui.detected.persistenceConf;
                            }
                            job.multiItems.add(item);
                        }
                        startFlashService(job);
                    }
                })
                .setNegativeButton(S.cancel(), null)
                .show();
    }

    private void scanExisting() {
        // Scan the connected drive alone — never needs a chosen file.
        if (drive == null) refreshDrives();
        if (drive == null) {
            Toast.makeText(this, S.noDrive(), Toast.LENGTH_LONG).show();
            return;
        }
        if (!usbManager.hasPermission(drive)) {
            scanPending = true;
            requestUsbPermission();
            return;
        }
        existingInfo.setText("🔍 …");
        final UsbDevice d = drive;
        new Thread(new Runnable() {
            @Override public void run() {
                VentoyAdd.Existing ex = null;
                String err = null;
                String name = null;
                UsbMassStorage io = null;
                try {
                    io = UsbMassStorage.open(usbManager, d);
                    name = io.displayName();
                    ex = VentoyAdd.probe(io);
                } catch (Exception e) {
                    err = String.valueOf(e.getMessage());
                } finally {
                    if (io != null) io.close();
                }
                final VentoyAdd.Existing fex = ex;
                final String ferr = err;
                final String fname = name;
                runOnUiThread(new Runnable() {
                    @Override public void run() {
                        existing = fex;
                        if (fname != null && drive == d) driveName = fname;
                        if (fex != null && fex.capacityBytes > 0 && drive == d) {
                            driveCapacity = fex.capacityBytes;
                            renderDrive();
                        }
                        if (ferr != null) existingInfo.setText(S.failed() + ferr);
                        renderExisting();
                        renderMultiTotal();
                    }
                });
            }
        }).start();
    }

    private void renderExisting() {
        if (existingList == null) return;
        existingList.removeAllViews();
        if (existing == null) return;
        StringBuilder info = new StringBuilder();
        info.append("🔌 ").append(driveName != null ? driveName
                : (drive != null ? deviceLabel(drive) : "USB"));
        if (existing.capacityBytes > 0)
            info.append(" · ").append(S.capacity()).append(": ")
                .append(fmtSize(existing.capacityBytes));
        info.append("\n").append(existing.isVentoy
                ? "🗂️ Ventoy ✅" : "ℹ️ " + S.t("ليست Ventoy", "Not Ventoy"));
        if (existing.scheme != null)
            info.append(" · ").append(existing.scheme);
        info.append("\n").append(S.fs()).append(": ")
            .append(existing.fsName != null ? existing.fsName
                    : S.t("غير معروف", "unknown"));
        if (existing.volumeLabel != null
                && !existing.volumeLabel.trim().isEmpty())
            info.append(" · ").append(S.volumeLabel()).append(": ")
                .append(existing.volumeLabel.trim());
        if (existing.freeBytes >= 0)
            info.append("\n").append(S.freeSpace(fmtSize(existing.freeBytes)));
        if (!existing.isVentoy) {
            info.append("\n").append(S.notVentoy());
            existingInfo.setText(info.toString());
            return;
        }
        info.append("\n").append(S.existingTitle())
            .append(" · ").append(existing.images.size());
        existingInfo.setText(info.toString());
        for (int i = 0; i < existing.images.size(); i++) {
            final String name = existing.images.get(i);
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setBackground(rounded(0xFF1B1029, 12));
            row.setPadding(dp(12), dp(8), dp(12), dp(8));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.setMargins(0, dp(6), 0, 0);
            row.setLayoutParams(lp);
            TextView t = text("💿 " + name + " · "
                    + fmtSize(existing.imageSizes.get(i)), 15, TEXT, false);
            t.setLayoutParams(new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            row.addView(t);
            Button del = new Button(this);
            del.setText("🗑️");
            del.setBackground(rounded(0xFF2A1030, 10));
            normalizeButton(del);
            del.setPadding(0, 0, 0, 0);
            LinearLayout.LayoutParams delLp = new LinearLayout.LayoutParams(dp(42), dp(42));
            delLp.setMarginStart(dp(10));
            del.setLayoutParams(delLp);
            del.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { confirmDeleteExisting(name); }
            });
            row.addView(del);
            existingList.addView(row);
        }
    }

    private void confirmDeleteExisting(final String name) {
        final UsbDevice confirmedDrive = drive;
        final long confirmedCapacity = driveCapacity;
        if (FlashService.state.running || drive == null) return;
        new AlertDialog.Builder(this)
                .setTitle(S.deleteExistingTitle())
                .setMessage("💿 " + name + "\n" + S.t(
                        "سيُحذف هذا النظام ومساحة حفظه فقط، وباقي الأنظمة تبقى.",
                        "Only this system and its persistence will be deleted; the rest stay."))
                .setPositiveButton(S.deleteYes(), new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        FlashService.Job job = new FlashService.Job();
                        if (!bindConfirmedDrive(job, confirmedDrive, confirmedCapacity)) return;
                        job.deleteExistingImage = name;
                        startFlashService(job);
                    }
                })
                .setNegativeButton(S.cancel(), null)
                .show();
    }

    // ---------------- PIN lock + decrypt ----------------
    private LinearLayout buildPinOverlay() {
        LinearLayout overlay = new LinearLayout(this);
        overlay.setOrientation(LinearLayout.VERTICAL);
        overlay.setGravity(Gravity.CENTER);
        overlay.setBackgroundColor(0xFF050308);
        overlay.setPadding(dp(28), dp(28), dp(28), dp(28));
        overlay.setLayoutParams(new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        pinTitle = text(S.enterPin(), 24, ACCENT, true);
        pinTitle.setGravity(Gravity.CENTER);
        overlay.addView(pinTitle);
        pinDots = text("○○○○", 34, TEXT, true);
        pinDots.setGravity(Gravity.CENTER);
        pinDots.setPadding(0, dp(14), 0, dp(18));
        overlay.addView(pinDots);
        String[] keys = {"1", "2", "3", "4", "5", "6", "7", "8", "9", "", "0", "⌫"};
        for (int r = 0; r < 4; r++) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER);
            for (int c = 0; c < 3; c++) {
                final String key = keys[r * 3 + c];
                Button b = new Button(this);
                b.setText(key);
                b.setTextSize(20);
                b.setTextColor(TEXT);
                b.setBackground(rounded(key.isEmpty() ? 0xFF050308 : 0xFF2A1B3D, 999));
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(76), dp(76));
                lp.setMargins(dp(8), dp(8), dp(8), dp(8));
                b.setLayoutParams(lp);
                b.setEnabled(!key.isEmpty());
                b.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) { pinKey(key); }
                });
                row.addView(b);
            }
            overlay.addView(row);
        }
        TextView warn = text(S.pinWarn(), 13, AMBER, false);
        warn.setGravity(Gravity.CENTER);
        warn.setPadding(0, dp(16), 0, 0);
        overlay.addView(warn);
        return overlay;
    }

    private void showPin(String title, int length, PinCallback cb) {
        pinTitle.setText(title);
        pinLength = length;
        pinEntered = "";
        pinCallback = cb;
        updatePinDots();
        pinOverlay.setVisibility(View.VISIBLE);
        pinOverlay.setAlpha(0f);
        pinOverlay.animate().alpha(1f).setDuration(260).start();
    }

    private void updatePinDots() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < pinLength; i++)
            sb.append(i < pinEntered.length() ? "●" : "○");
        pinDots.setText(sb.toString());
    }

    private void pinKey(String key) {
        if (key.equals("⌫")) {
            if (!pinEntered.isEmpty())
                pinEntered = pinEntered.substring(0, pinEntered.length() - 1);
        } else if (pinEntered.length() < pinLength) {
            pinEntered += key;
        }
        updatePinDots();
        if (pinEntered.length() == pinLength && pinCallback != null) {
            final String pin = pinEntered;
            final PinCallback cb = pinCallback;
            pinCallback = null;
            pinOverlay.postDelayed(new Runnable() {
                @Override public void run() { cb.onPin(pin); }
            }, 160);
        }
    }

    private void hidePin() {
        pinOverlay.animate().alpha(0f).setDuration(220)
                .withEndAction(new Runnable() {
                    @Override public void run() { pinOverlay.setVisibility(View.GONE); }
                }).start();
    }

    private void shakePin() {
        pinDots.animate().translationX(dp(14)).setDuration(60)
                .withEndAction(new Runnable() {
                    @Override public void run() {
                        pinDots.animate().translationX(-dp(14)).setDuration(60)
                                .withEndAction(new Runnable() {
                                    @Override public void run() {
                                        pinDots.animate().translationX(0).setDuration(60).start();
                                    }
                                }).start();
                    }
                }).start();
    }

    private boolean pinIsSet() {
        SharedPreferences prefs = getSharedPreferences("flasher", MODE_PRIVATE);
        return prefs.contains("pin_verifier")
                && !prefString(prefs, "pin_verifier").isEmpty()
                && !prefString(prefs, "pin_salt").isEmpty();
    }

    private void maybeLock() {
        if (!pinIsSet() || sessionUnlocked) return;
        final SharedPreferences prefs = getSharedPreferences("flasher", MODE_PRIVATE);
        final int len = prefPinLength();
        showPin(S.enterPin(), len, new PinCallback() {
            @Override public void onPin(final String pin) {
                new Thread(new Runnable() {
                    @Override public void run() {
                        boolean ok = false;
                        try {
                            byte[] salt = android.util.Base64.decode(
                                    prefString(prefs, "pin_salt"), android.util.Base64.DEFAULT);
                            ok = Crypto.checkVerifier(pin.toCharArray(), salt,
                                    prefString(prefs, "pin_verifier"));
                        } catch (Exception ignored) { }
                        final boolean fok = ok;
                        runOnUiThread(new Runnable() {
                            @Override public void run() {
                                if (fok) {
                                    sessionUnlocked = true;
                                    hidePin();
                                } else {
                                    Toast.makeText(MainActivity.this, S.wrongPin(),
                                            Toast.LENGTH_SHORT).show();
                                    shakePin();
                                    maybeLockRetry(len);
                                }
                            }
                        });
                    }
                }).start();
            }
        });
    }

    private void maybeLockRetry(int len) {
        pinEntered = "";
        updatePinDots();
        final SharedPreferences prefs = getSharedPreferences("flasher", MODE_PRIVATE);
        pinCallback = new PinCallback() {
            @Override public void onPin(String pin) { verifyUnlock(pin, prefs, len); }
        };
    }

    private void verifyUnlock(final String pin, final SharedPreferences prefs, final int len) {
        new Thread(new Runnable() {
            @Override public void run() {
                boolean ok = false;
                try {
                    byte[] salt = android.util.Base64.decode(
                            prefString(prefs, "pin_salt"), android.util.Base64.DEFAULT);
                    ok = Crypto.checkVerifier(pin.toCharArray(), salt,
                            prefString(prefs, "pin_verifier"));
                } catch (Exception ignored) { }
                final boolean fok = ok;
                runOnUiThread(new Runnable() {
                    @Override public void run() {
                        if (fok) {
                            sessionUnlocked = true;
                            hidePin();
                        } else {
                            Toast.makeText(MainActivity.this, S.wrongPin(),
                                    Toast.LENGTH_SHORT).show();
                            shakePin();
                            maybeLockRetry(len);
                        }
                    }
                });
            }
        }).start();
    }

    private void startCreatePin(final int len) {
        showPin(S.createPin(), len, new PinCallback() {
            @Override public void onPin(final String first) {
                showPin(S.confirmPin(), len, new PinCallback() {
                    @Override public void onPin(String second) {
                        if (!first.equals(second)) {
                            Toast.makeText(MainActivity.this, S.wrongPin(),
                                    Toast.LENGTH_SHORT).show();
                            shakePin();
                            hidePin();
                            return;
                        }
                        savePin(first, len);
                    }
                });
            }
        });
    }

    private void choosePinLengthThenCreate() {
        // NOTE: setMessage()+setItems() hides the items on Android,
        // leaving a warning-only dialog. Use buttons for the length.
        new AlertDialog.Builder(this)
                .setTitle(S.createPin())
                .setMessage(S.pinWarn() + "\n\n" + S.pinLength() + ":")
                .setPositiveButton(S.digits(4),
                        new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        startCreatePin(4);
                    }
                })
                .setNeutralButton(S.digits(6),
                        new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        startCreatePin(6);
                    }
                })
                .setNegativeButton(S.cancel(), null)
                .show();
    }

    private void pinSettings() {
        if (!pinIsSet()) {
            choosePinLengthThenCreate();
        } else {
            new AlertDialog.Builder(this)
                    .setTitle(S.pinLock() + " (" + S.digits(prefPinLength()) + ")")
                    .setItems(new String[]{S.pinOff(),
                            S.t("تغيير الرقم (4 أو 6)", "Change PIN (4 or 6)")},
                            new DialogInterface.OnClickListener() {
                        @Override public void onClick(DialogInterface d, final int which) {
                            final SharedPreferences prefs =
                                    getSharedPreferences("flasher", MODE_PRIVATE);
                            final int len = prefPinLength();
                            showPin(S.enterPin(), len, new PinCallback() {
                                @Override public void onPin(final String pin) {
                                    new Thread(new Runnable() {
                                        @Override public void run() {
                                            boolean ok = false;
                                            try {
                                                byte[] salt = android.util.Base64.decode(
                                                        prefString(prefs, "pin_salt"),
                                                        android.util.Base64.DEFAULT);
                                                ok = Crypto.checkVerifier(pin.toCharArray(),
                                                        salt, prefString(prefs, "pin_verifier"));
                                            } catch (Exception ignored) { }
                                            final boolean fok = ok;
                                            runOnUiThread(new Runnable() {
                                                @Override public void run() {
                                                    if (fok && which == 1) {
                                                        sessionUnlocked = true;
                                                        hidePin();
                                                        choosePinLengthThenCreate();
                                                    } else if (fok) {
                                                        prefs.edit().remove("pin_verifier")
                                                                .remove("pin_salt")
                                                                .remove("pin_length").apply();
                                                        sessionUnlocked = true;
                                                        hidePin();
                                                        Toast.makeText(MainActivity.this,
                                                                S.pinOff(), Toast.LENGTH_SHORT).show();
                                                    } else {
                                                        Toast.makeText(MainActivity.this,
                                                                S.wrongPin(), Toast.LENGTH_SHORT).show();
                                                        shakePin();
                                                        hidePin();
                                                    }
                                                }
                                            });
                                        }
                                    }).start();
                                }
                            });
                        }
                    })
                    .setNegativeButton(S.cancel(), null)
                    .show();
        }
    }

    private void savePin(final String pin, final int len) {
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    byte[] salt = Crypto.randomBytes(16);
                    String verifier = Crypto.verifier(pin.toCharArray(), salt);
                    getSharedPreferences("flasher", MODE_PRIVATE).edit()
                            .putString("pin_salt", android.util.Base64.encodeToString(
                                    salt, android.util.Base64.DEFAULT))
                            .putString("pin_verifier", verifier)
                            .putInt("pin_length", len)
                            .apply();
                    sessionUnlocked = true;
                    runOnUiThread(new Runnable() {
                        @Override public void run() {
                            hidePin();
                            Toast.makeText(MainActivity.this, S.pinSet(),
                                    Toast.LENGTH_SHORT).show();
                        }
                    });
                } catch (Exception e) {
                    runOnUiThread(new Runnable() {
                        @Override public void run() { hidePin(); }
                    });
                }
            }
        }).start();
    }

    private void pickDecryptFile() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.setType("*/*");
        i.addCategory(Intent.CATEGORY_OPENABLE);
        startActivityForResult(i, REQ_DECRYPT_PICK);
    }

    private void handleDecryptPick(Intent data) {
        pendingDecryptUri = data.getData();
        if (pendingDecryptUri == null) return;
        final EditText input = new EditText(this);
        input.setInputType(InputType.TYPE_CLASS_NUMBER
                | InputType.TYPE_NUMBER_VARIATION_PASSWORD);
        applyPinFilters(input, 6);
        input.setHint(S.enterPin() + " (" + S.digits(4) + " / " + S.digits(6) + ")");
        new AlertDialog.Builder(this)
                .setTitle(S.decryptFile())
                .setView(input)
                .setPositiveButton(S.decryptFile(), new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        pendingDecryptPin = input.getText().toString().trim();
                        if (!(pendingDecryptPin.matches("\\d{4}")
                                || pendingDecryptPin.matches("\\d{6}"))) {
                            Toast.makeText(MainActivity.this,
                                    S.enterPin() + " (" + S.digits(4)
                                    + " / " + S.digits(6) + ")",
                                    Toast.LENGTH_LONG).show();
                            return;
                        }
                        Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                        i.setType("application/octet-stream");
                        i.addCategory(Intent.CATEGORY_OPENABLE);
                        i.putExtra(Intent.EXTRA_TITLE, "persistence.dat");
                        startActivityForResult(i, REQ_DECRYPT_SAVE);
                    }
                })
                .setNegativeButton(S.cancel(), null)
                .show();
    }

    private void handleDecryptSave(Intent data) {
        final Uri outUri = data.getData();
        if (outUri == null || pendingDecryptUri == null) return;
        final Uri inUri = pendingDecryptUri;
        final String pin = pendingDecryptPin;
        new Thread(new Runnable() {
            @Override public void run() {
                String result;
                try {
                    InputStream raw = getContentResolver().openInputStream(inUri);
                    InputStream dec = Crypto.decryptingStream(raw, pin.toCharArray());
                    java.io.OutputStream out = getContentResolver().openOutputStream(outUri);
                    byte[] buf = new byte[256 * 1024];
                    int r;
                    while ((r = dec.read(buf)) >= 0) out.write(buf, 0, r);
                    out.close();
                    dec.close();
                    result = S.doneOk();
                } catch (Exception e) {
                    result = S.failed() + e.getMessage();
                }
                final String fr = result;
                runOnUiThread(new Runnable() {
                    @Override public void run() {
                        Toast.makeText(MainActivity.this, fr, Toast.LENGTH_LONG).show();
                    }
                });
            }
        }).start();
    }

    static String fmtSize(long bytes) {
        if (bytes < 0) return "—";
        if (bytes < 1024) return bytes + " B";
        String[] units = {"KB", "MB", "GB", "TB"};
        double v = bytes;
        int u = -1;
        while (v >= 1024 && u < units.length - 1) { v /= 1024; u++; }
        return String.format(Locale.US, "%.1f %s", v, units[u]);
    }

    private String fmtEta(long sec) {
        if (sec < 60) return sec + "s";
        if (sec < 3600) return (sec / 60) + "m " + (sec % 60) + "s";
        return (sec / 3600) + "h " + ((sec % 3600) / 60) + "m";
    }
}
