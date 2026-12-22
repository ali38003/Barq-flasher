package android.hardware.usb;

public final class UsbInterface {
    private final UsbEndpoint[] endpoints = {new UsbEndpoint(0x81), new UsbEndpoint(2)};
    public int getId() { return 0; }
    public int getInterfaceClass() { return 8; }
    public int getInterfaceSubclass() { return 6; }
    public int getInterfaceProtocol() { return 80; }
    public int getEndpointCount() { return endpoints.length; }
    public UsbEndpoint getEndpoint(int index) { return endpoints[index]; }
}
