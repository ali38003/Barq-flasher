package android.hardware.usb;

public final class UsbEndpoint {
    private final int address;
    UsbEndpoint(int address) { this.address = address; }
    public int getDirection() { return address & 128; }
    public int getAddress() { return address; }
    public int getType() { return 2; }
    public int getMaxPacketSize() { return 512; }
}
