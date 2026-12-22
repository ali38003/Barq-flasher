package android.hardware.usb;

public abstract class UsbDeviceConnection {
    public abstract boolean claimInterface(UsbInterface iface, boolean force);
    public abstract boolean releaseInterface(UsbInterface iface);
    public abstract void close();
    public abstract int controlTransfer(int type, int request, int value, int index,
                                        byte[] buf, int length, int timeout);
    public abstract int bulkTransfer(UsbEndpoint ep, byte[] buf, int off, int len, int timeout);
}
