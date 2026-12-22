package android.hardware.usb;

import java.util.HashMap;

public final class UsbManager {
    private final UsbDevice device;
    private final UsbDeviceConnection connection;
    public UsbManager(UsbDevice device, UsbDeviceConnection connection) {
        this.device = device;
        this.connection = connection;
    }
    public UsbDeviceConnection openDevice(UsbDevice d) {
        if (d != device) throw new AssertionError("unexpected device");
        return connection;
    }
    public HashMap<String, UsbDevice> getDeviceList() {
        HashMap<String, UsbDevice> devices = new HashMap<String, UsbDevice>();
        devices.put("fixture", device);
        return devices;
    }
}
