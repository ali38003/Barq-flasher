package com.ali.flasher;

import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * USB Mass Storage (Bulk-Only Transport) + SCSI transparent command set.
 * Written from the USB MSC BOT / SPC specifications. No root needed:
 * Android USB Host API gives raw block access to flash drives and SD readers.
 */
public class UsbMassStorage implements BlockIO {
    private static final int CBW_SIGNATURE = 0x43425355; // "USBC"
    private static final int CSW_SIGNATURE = 0x53425355; // "USBS"
    private static final int TIMEOUT_MS = 30000;
    // A single Android bulkTransfer() of 256 KiB fails instantly (-1) on many
    // hosts (seen on HONOR Magic V6 + SanDisk Cruzer: small commands worked,
    // first 256 KiB data phase died at 0 bytes). Cap every bulkTransfer at
    // 16 KiB and adapt the SCSI command size between 4 KiB and 128 KiB.
    private static final int MAX_BULK_CHUNK = 16 * 1024;
    private static final int MIN_TRANSFER_BYTES = 4 * 1024;
    // 64 KiB cap (was 128): on the Cruzer the write cache filled up ~186 MB in
    // and the OUT endpoint then refused even the 31-byte CBW. Smaller commands
    // plus periodic SYNCHRONIZE CACHE keep the drive from stalling that hard.
    private static final int MAX_TRANSFER_BYTES = 64 * 1024;
    private static final int MAX_ATTEMPTS = 12;
    private static final long SYNC_EVERY_BYTES = 8L * 1024 * 1024;

    private final UsbManager mgr;
    private UsbDevice device;
    private UsbDeviceConnection conn;
    private UsbInterface iface;
    private UsbEndpoint epIn;
    private UsbEndpoint epOut;
    private final int vendorId, productId;
    private long bytesSinceSync = 0;
    private double latencyEmaMs = 0; // health monitor: per-command latency
    private int lun = 0;
    private int tag = 1;
    private int blockSize = 512;
    private long totalBlocks = 0;
    private int transferBytes = 32 * 1024; // adaptive, grows/shrinks at runtime
    private int successStreak = 0;
    private String vendor = "", product = "";

    private UsbMassStorage(UsbManager m, UsbDevice d, UsbDeviceConnection c, UsbInterface i,
                           UsbEndpoint in, UsbEndpoint out) {
        mgr = m; device = d; conn = c; iface = i; epIn = in; epOut = out;
        vendorId = d.getVendorId(); productId = d.getProductId();
    }

    /** Find a mass-storage interface (class 8, subclass 6=SCSI, protocol 80=BOT). */
    public static UsbInterface findInterface(UsbDevice d) {
        UsbInterface fallback = null;
        for (int i = 0; i < d.getInterfaceCount(); i++) {
            UsbInterface itf = d.getInterface(i);
            if (itf.getInterfaceClass() == UsbConstants.USB_CLASS_MASS_STORAGE) {
                if (itf.getInterfaceSubclass() == 6 && itf.getInterfaceProtocol() == 80)
                    return itf;
                if (fallback == null) fallback = itf;
            }
        }
        return fallback;
    }

    public static boolean isMassStorage(UsbDevice d) {
        return findInterface(d) != null;
    }

    public static UsbMassStorage open(UsbManager mgr, UsbDevice d) throws IOException {
        UsbInterface itf = findInterface(d);
        if (itf == null) throw new IOException("not a mass-storage device");
        UsbEndpoint in = null, out = null;
        for (int i = 0; i < itf.getEndpointCount(); i++) {
            UsbEndpoint ep = itf.getEndpoint(i);
            if (ep.getType() == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                if (ep.getDirection() == UsbConstants.USB_DIR_IN) in = ep; else out = ep;
            }
        }
        if (in == null || out == null) throw new IOException("bulk endpoints missing");
        UsbDeviceConnection conn = mgr.openDevice(d);
        if (conn == null) throw new IOException("cannot open device (permission?)");
        if (!conn.claimInterface(itf, true)) {
            conn.close();
            throw new IOException("cannot claim interface");
        }
        UsbMassStorage s = new UsbMassStorage(mgr, d, conn, itf, in, out);
        try {
            s.init();
        } catch (IOException e) {
            s.close();
            throw e;
        }
        return s;
    }

    private void init() throws IOException {
        int maxLun = 0;
        byte[] buf = new byte[1];
        int r = conn.controlTransfer(0xA1, 0xFE, 0, iface.getId(), buf, 1, 5000);
        if (r == 1) maxLun = buf[0] & 0xFF;
        IOException last = null;
        for (int l = 0; l <= Math.min(maxLun, 7); l++) {
            lun = l;
            try {
                inquiry();
                waitReady();
                readCapacity();
                if (totalBlocks > 0) return;
            } catch (IOException e) {
                last = e;
            }
        }
        throw last != null ? last : new IOException("no readable LUN / no media inserted");
    }

    private void inquiry() throws IOException {
        byte[] cb = new byte[6];
        cb[0] = 0x12; cb[4] = 36;
        byte[] data = new byte[36];
        exec(cb, data, 0, 36, true);
        vendor = ascii(data, 8, 8);
        product = ascii(data, 16, 16);
    }

    private void waitReady() throws IOException {
        for (int i = 0; i < 20; i++) {
            try {
                exec(new byte[6], null, 0, 0, false); // TEST UNIT READY
                return;
            } catch (IOException e) {
                requestSense();
                sleep(250);
            }
        }
        throw new IOException("device not ready (no card inserted?)");
    }

    private void readCapacity() throws IOException {
        byte[] cb = new byte[10];
        cb[0] = 0x25;
        byte[] data = new byte[8];
        exec(cb, data, 0, 8, true);
        ByteBuffer bb = ByteBuffer.wrap(data).order(ByteOrder.BIG_ENDIAN);
        long lastLba = bb.getInt(0) & 0xFFFFFFFFL;
        blockSize = bb.getInt(4);
        if (blockSize <= 0 || blockSize > 65536) blockSize = 512;
        if (lastLba == 0xFFFFFFFFL) {
            // READ CAPACITY(16)
            byte[] cb16 = new byte[16];
            cb16[0] = (byte) 0x9E; cb16[1] = 0x10;
            cb16[13] = 32; // allocation length
            byte[] d32 = new byte[32];
            exec(cb16, d32, 0, 32, true);
            ByteBuffer b2 = ByteBuffer.wrap(d32).order(ByteOrder.BIG_ENDIAN);
            lastLba = b2.getLong(0);
            blockSize = b2.getInt(8);
            if (blockSize <= 0 || blockSize > 65536) blockSize = 512;
        }
        totalBlocks = lastLba + 1;
    }

    private String ascii(byte[] b, int off, int len) {
        StringBuilder sb = new StringBuilder();
        for (int i = off; i < off + len && i < b.length; i++) {
            int c = b[i] & 0xFF;
            if (c >= 32 && c < 127) sb.append((char) c);
        }
        return sb.toString().trim();
    }

    private static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    /** Execute one SCSI command via BOT. data may be null when len==0. */
    private synchronized void exec(byte[] cb, byte[] data, int off, int len, boolean in)
            throws IOException {
        int myTag = tag++;
        ByteBuffer cbw = ByteBuffer.allocate(31).order(ByteOrder.LITTLE_ENDIAN);
        cbw.putInt(CBW_SIGNATURE);
        cbw.putInt(myTag);
        cbw.putInt(len);
        cbw.put((byte) (in ? 0x80 : 0x00));
        cbw.put((byte) lun);
        cbw.put((byte) cb.length);
        cbw.put(cb);
        byte[] cbwBytes = cbw.array();
        int cbwR = bulk(epOut, cbwBytes, 0, 31);
        if (cbwR != 31) {
            resetRecovery();
            throw new IOException("CBW write failed (r=" + cbwR + ")");
        }
        if (len > 0) {
            UsbEndpoint ep = in ? epIn : epOut;
            int done = 0;
            int zeros = 0;
            while (done < len) {
                int chunk = Math.min(len - done, MAX_BULK_CHUNK);
                int n = bulk(ep, data, off + done, chunk);
                if (n < 0) {
                    resetRecovery();
                    throw new IOException("data phase failed at " + done + "/" + len
                            + " (chunk=" + chunk + ")");
                }
                if (n == 0) {
                    if (++zeros > 100) {
                        resetRecovery();
                        throw new IOException("data phase stalled at " + done + "/" + len);
                    }
                    sleep(10); continue;
                }
                zeros = 0;
                done += n;
            }
        }
        byte[] csw = new byte[13];
        int n = bulk(epIn, csw, 0, 13);
        if (n != 13) {
            // One retry after clearing halt, per BOT spec. Never send the next
            // CBW until this CSW is consumed or the pipe has been reset.
            clearHalt(epIn);
            sleep(100);
            n = bulk(epIn, csw, 0, 13);
            if (n != 13) {
                resetRecovery();
                throw new IOException("CSW read failed (r=" + n + ")");
            }
        }
        ByteBuffer bb = ByteBuffer.wrap(csw).order(ByteOrder.LITTLE_ENDIAN);
        if (bb.getInt(0) != CSW_SIGNATURE) {
            resetRecovery();
            throw new IOException("bad CSW signature");
        }
        int status = csw[12] & 0xFF;
        if (status != 0) {
            String sense = requestSense();
            if (status == 2) resetRecovery();
            throw new IOException("SCSI error status=" + status + " " + sense);
        }
    }

    private int bulk(UsbEndpoint ep, byte[] buf, int off, int len) {
        return bulk(ep, buf, off, len, TIMEOUT_MS);
    }

    private int bulk(UsbEndpoint ep, byte[] buf, int off, int len, int timeoutMs) {
        // bulkTransfer(endpoint, buffer, offset, length, timeout); minSdk 26, safe.
        return conn.bulkTransfer(ep, buf, off, len, timeoutMs);
    }

    private String requestSense() {
        try {
            byte[] cb = new byte[6];
            cb[0] = 0x03; cb[4] = 18;
            byte[] data = new byte[18];
            // direct exec without recursion into error path
            int myTag = tag++;
            ByteBuffer cbw = ByteBuffer.allocate(31).order(ByteOrder.LITTLE_ENDIAN);
            cbw.putInt(CBW_SIGNATURE); cbw.putInt(myTag); cbw.putInt(18);
            cbw.put((byte) 0x80); cbw.put((byte) lun); cbw.put((byte) 6); cbw.put(cb);
            if (bulk(epOut, cbw.array(), 0, 31) != 31) return "";
            int got = 0;
            while (got < 18) {
                int n = bulk(epIn, data, got, 18 - got);
                if (n <= 0) break;
                got += n;
            }
            byte[] csw = new byte[13];
            bulk(epIn, csw, 0, 13);
            int key = data[2] & 0x0F, asc = data[12] & 0xFF, ascq = data[13] & 0xFF;
            return "sense key=" + key + " asc=" + asc + "/" + ascq;
        } catch (Exception e) {
            return "";
        }
    }

    /** CLEAR_FEATURE(ENDPOINT_HALT) — public API has no clearHalt(). */
    private void clearHalt(UsbEndpoint ep) {
        try {
            conn.controlTransfer(0x02, 1, 0, ep.getAddress(), null, 0, 5000);
        } catch (Exception ignored) { }
    }

    /** BOT reset recovery, spec order: Mass Storage Reset, then CLEAR_HALT
     *  on the IN endpoint, then on the OUT endpoint, then drain any stale
     *  bytes (e.g. a late CSW) so the next CBW starts on a clean pipe. */
    private void resetRecovery() {
        try {
            conn.controlTransfer(0x21, 0xFF, 0, iface.getId(), null, 0, 5000);
            sleep(150);
            clearHalt(epIn);
            clearHalt(epOut);
            sleep(150);
            drainIn();
        } catch (Exception ignored) { }
    }

    private void drainIn() {
        byte[] junk = new byte[512];
        for (int i = 0; i < 4; i++) {
            int n;
            try { n = bulk(epIn, junk, 0, junk.length, 150); }
            catch (Exception e) { return; }
            if (n <= 0) return;
        }
    }

    /** Full reconnect: release + close, re-find the device (it may have
     *  re-enumerated with a new id after a stall/power dip), reopen,
     *  re-claim the interface and re-initialise. Returns success. */
    private synchronized boolean reconnect() {
        try { conn.releaseInterface(iface); } catch (Exception ignored) { }
        try { conn.close(); } catch (Exception ignored) { }
        sleep(600);
        UsbDevice d = findCurrentDevice();
        if (d == null) return false;
        UsbInterface itf = findInterface(d);
        if (itf == null) return false;
        UsbEndpoint in = null, out = null;
        for (int i = 0; i < itf.getEndpointCount(); i++) {
            UsbEndpoint ep = itf.getEndpoint(i);
            if (ep.getType() == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                if (ep.getDirection() == UsbConstants.USB_DIR_IN) in = ep; else out = ep;
            }
        }
        if (in == null || out == null) return false;
        UsbDeviceConnection c = mgr.openDevice(d);
        if (c == null) return false;
        if (!c.claimInterface(itf, true)) { c.close(); return false; }
        device = d; conn = c; iface = itf; epIn = in; epOut = out;
        transferBytes = 16 * 1024;
        successStreak = 0;
        bytesSinceSync = 0;
        try {
            init();
            return totalBlocks > 0;
        } catch (IOException e) {
            return false;
        }
    }

    private UsbDevice findCurrentDevice() {
        UsbDevice match = null;
        for (UsbDevice d : mgr.getDeviceList().values()) {
            if (d.getDeviceId() == device.getDeviceId()) return d;
            if (d.getVendorId() == vendorId && d.getProductId() == productId
                    && isMassStorage(d)) match = d;
        }
        return match;
    }

    @Override public int blockSize() { return blockSize; }
    @Override public long totalBlocks() { return totalBlocks; }

    @Override
    public void write(long lba, byte[] buf, int off, int len) throws IOException {
        transfer(false, lba, buf, off, len);
    }

    @Override
    public void read(long lba, byte[] buf, int off, int len) throws IOException {
        transfer(true, lba, buf, off, len);
    }

    /**
     * Adaptive READ(10)/WRITE(10): start at 32 KiB per command, grow to
     * 128 KiB after a streak of successes. On any failure the device is
     * reset (Mass Storage Reset + CLEAR_HALT, inside exec), readiness is
     * re-checked, the command size is halved, and the same segment is
     * retried — a segment only fails the whole job after MAX_ATTEMPTS.
     * Retrying a WRITE of the same LBA/data is idempotent.
     */
    private synchronized void transfer(boolean in, long lba, byte[] buf, int off, int len)
            throws IOException {
        int blocks = len / blockSize;
        int doneBlocks = 0;
        while (doneBlocks < blocks) {
            int maxBlocks = Math.max(1, transferBytes / blockSize);
            int n = Math.min(blocks - doneBlocks, maxBlocks);
            IOException last = null;
            boolean ok = false;
            for (int attempt = 1; attempt <= MAX_ATTEMPTS && !ok; attempt++) {
                if (Thread.currentThread().isInterrupted())
                    throw new IOException(S.t("أُلغي العمل", "Cancelled"));
                byte[] cb = new byte[10];
                cb[0] = (byte) (in ? 0x28 : 0x2A); // READ(10) / WRITE(10)
                put32(cb, 2, lba + doneBlocks);
                cb[7] = (byte) (n >> 8); cb[8] = (byte) n;
                long t0 = System.currentTimeMillis();
                try {
                    exec(cb, buf, off + doneBlocks * blockSize, n * blockSize, in);
                    ok = true;
                    long dur = System.currentTimeMillis() - t0;
                    latencyEmaMs = latencyEmaMs == 0 ? dur
                            : latencyEmaMs * 0.8 + dur * 0.2;
                    if (!in) {
                        bytesSinceSync += (long) n * blockSize;
                        if (bytesSinceSync >= SYNC_EVERY_BYTES) {
                            bytesSinceSync = 0;
                            syncQuiet(); // flush drive cache before it chokes
                        }
                    }
                    if (dur > 2500 || latencyEmaMs > 1500) {
                        // Drive is slowing down (cache pressure): back off
                        // proactively instead of pushing until it stalls.
                        transferBytes = Math.max(MIN_TRANSFER_BYTES, transferBytes / 2);
                        successStreak = 0;
                        sleep(200);
                    } else if (latencyEmaMs > 700) {
                        // Warming up: gentle pacing pause between commands
                        // so the write cache drains instead of filling.
                        sleep(40);
                    }
                } catch (IOException e) {
                    last = e;
                    successStreak = 0;
                    if (attempt == MAX_ATTEMPTS) break;
                    transferBytes = Math.max(MIN_TRANSFER_BYTES, transferBytes / 2);
                    n = Math.min(n, Math.max(1, transferBytes / blockSize));
                    // Escalating backoff: a stalled Cruzer needs seconds, not
                    // the old 120ms*attempt. 0.4s -> 0.8 -> 1.6 -> 3.2 -> 6.4 -> 8s.
                    long backoff = Math.min(8000L, 400L << Math.min(attempt - 1, 4));
                    sleep(backoff);
                    String msg = String.valueOf(e.getMessage());
                    boolean pipeDead = msg.contains("CBW") || msg.contains("CSW");
                    if (attempt >= 3 && (pipeDead || attempt % 3 == 0)) {
                        // Reset alone is not reviving the pipe: fully reopen.
                        if (!reconnect()) {
                            // Drive may be physically unplugged: give Ali a
                            // window to replug it; findCurrentDevice() picks
                            // up the re-enumerated device automatically.
                            sleep(3000);
                            reconnect();
                        }
                        n = Math.min(n, Math.max(1, transferBytes / blockSize));
                    }
                    waitReadyQuiet();
                }
            }
            if (!ok) {
                String sense = requestSense();
                throw new IOException(S.t(
                        "فشلت " + (in ? "القراءة" : "الكتابة") + " عند القطاع "
                                + (lba + doneBlocks) + " بعد " + MAX_ATTEMPTS
                                + " محاولات (أصغر حجم نقل " + (n * blockSize)
                                + " بايت): " + (last != null ? last.getMessage() : "")
                                + (sense.isEmpty() ? "" : " | " + sense)
                                + " — افصل الفلاشة وركّبها ثم اضغط «استئناف من حيث توقف»، أو جرّب محوّل OTG آخر",
                        (in ? "Read" : "Write") + " failed at LBA " + (lba + doneBlocks)
                                + " after " + MAX_ATTEMPTS + " attempts (smallest transfer "
                                + (n * blockSize) + " B): "
                                + (last != null ? last.getMessage() : "")
                                + (sense.isEmpty() ? "" : " | " + sense)
                                + " — replug the drive and tap Resume, or try another OTG adapter"));
            }
            doneBlocks += n;
            if (++successStreak >= 32 && latencyEmaMs < 700
                    && transferBytes < MAX_TRANSFER_BYTES) {
                transferBytes = Math.min(MAX_TRANSFER_BYTES, transferBytes * 2);
                successStreak = 0;
            }
        }
    }

    /** SYNCHRONIZE CACHE(10), best-effort; clears unit-attention after. */
    private void syncQuiet() {
        byte[] cb = new byte[10];
        cb[0] = 0x35;
        try {
            exec(cb, null, 0, 0, false);
        } catch (IOException e) {
            waitReadyQuiet();
        }
    }

    /** TEST UNIT READY loop that never throws; clears unit-attention after resets. */
    private void waitReadyQuiet() {
        for (int i = 0; i < 20; i++) {
            if (Thread.currentThread().isInterrupted()) return;
            try {
                exec(new byte[6], null, 0, 0, false);
                return;
            } catch (IOException e) {
                requestSense();
                sleep(400);
            }
        }
    }

    private static void put32(byte[] b, int off, long v) {
        b[off] = (byte) (v >> 24); b[off + 1] = (byte) (v >> 16);
        b[off + 2] = (byte) (v >> 8); b[off + 3] = (byte) v;
    }

    @Override
    public void sync() throws IOException {
        byte[] cb = new byte[10];
        cb[0] = 0x35; // SYNCHRONIZE CACHE(10)
        try { exec(cb, null, 0, 0, false); } catch (IOException ignored) { }
    }

    @Override
    public String displayName() {
        String n = (vendor + " " + product).trim();
        if (n.isEmpty()) {
            String pn = device.getProductName();
            n = pn != null ? pn : "USB";
        }
        return n;
    }

    @Override
    public void close() {
        try { conn.releaseInterface(iface); } catch (Exception ignored) { }
        try { conn.close(); } catch (Exception ignored) { }
    }
}
