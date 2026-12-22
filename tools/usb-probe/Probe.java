package com.ali.barqprobe;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.*;
import android.hardware.usb.*;
import android.os.Bundle;
import android.widget.*;
import com.ali.flasher.UsbMassStorage;

public final class Probe extends Activity {
    private static final String ACTION="com.ali.barqprobe.GRANT";
    private UsbManager usb;
    private UsbDevice selected;
    private TextView report;
    private Button start;
    private final BroadcastReceiver permission=new BroadcastReceiver() {
        public void onReceive(Context c, Intent intent) {
            if (ACTION.equals(intent.getAction()) && selected!=null) {
                UsbDevice device=selected;
                selected=null;
                inspect(device);
            }
        }
    };

    public void onCreate(Bundle state) {
        super.onCreate(state);
        usb=(UsbManager)getSystemService(USB_SERVICE);
        ScrollView scroll=new ScrollView(this);
        LinearLayout body=new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        int pad=(int)(20*getResources().getDisplayMetrics().density);
        body.setPadding(pad,pad,pad,pad);
        scroll.addView(body);
        TextView hint=new TextView(this);
        hint.setText("أغلق برق وأي ملفات مفتوحة على الفلاشة قبل الفحص. قد ينقطع وصول مدير الملفات مؤقتًا. الفحص للقراءة فقط.");
        body.addView(hint);
        start=new Button(this);
        start.setText("فحص الفلاشة");
        body.addView(start);
        report=new TextView(this);
        report.setTextIsSelectable(true);
        report.setTextDirection(TextView.TEXT_DIRECTION_LTR);
        body.addView(report);
        setContentView(scroll);
        if(android.os.Build.VERSION.SDK_INT>=33)
            registerReceiver(permission,new IntentFilter(ACTION),Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(permission,new IntentFilter(ACTION));
        start.setOnClickListener(v -> {
            UsbDevice drive=null;
            for(UsbDevice d:usb.getDeviceList().values()) {
                if(!UsbMassStorage.isMassStorage(d)) continue;
                if(drive!=null) { report.setText("وصّل فلاشة واحدة فقط"); return; }
                drive=d;
            }
            if(drive==null) { report.setText("ما ظهرت وحدة تخزين USB للنظام"); return; }
            start.setEnabled(false);
            try {
                if(usb.hasPermission(drive)) inspect(drive);
                else {
                    selected=drive;
                    usb.requestPermission(drive,PendingIntent.getBroadcast(this,0,
                            new Intent(ACTION).setPackage(getPackageName()),PendingIntent.FLAG_IMMUTABLE));
                }
            } catch(RuntimeException e) { selected=null; finishReport(e.toString()); }
        });
    }

    private void inspect(UsbDevice d) {
        if(!usb.hasPermission(d)) { finishReport("لم يُمنح إذن USB"); return; }
        report.setText("جارٍ فحص الاتصال والسعة…");
        new Thread(() -> {
            String result=UsbMassStorage.diagnose(usb,d);
            runOnUiThread(() -> finishReport(result));
        }).start();
    }
    private void finishReport(String result) {
        report.setText(result);
        start.setEnabled(true);
    }
    protected void onDestroy() {
        unregisterReceiver(permission);
        super.onDestroy();
    }
}
