package android.hardware.usb;

public final class UsbDevice {
    private final UsbInterface iface = new UsbInterface();
    public int getVendorId() { return 1; }
    public int getProductId() { return 2; }
    public int getDeviceId() { return 3; }
    public String getProductName() { return "Test device"; }
    public int getInterfaceCount() { return 1; }
    public UsbInterface getInterface(int i) {
        if (i != 0) throw new AssertionError("interface index");
        return iface;
    }
}
