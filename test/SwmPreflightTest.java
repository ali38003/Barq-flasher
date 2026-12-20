package test;

import com.ali.flasher.Iso9660;
import com.ali.flasher.SwmPreflight;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

public final class SwmPreflightTest implements Iso9660.Source {
    private final byte[] data = new byte[8192];
    public InputStream open() { return new ByteArrayInputStream(data); }
    public long size() { return data.length; }
    public String name() { return "fixture.iso"; }

    private Iso9660.Entry part(int number, int count) {
        Iso9660.Entry e = new Iso9660.Entry();
        e.path = "SOURCES/INSTALL" + (number == 1 ? "" : Integer.toString(number)) + ".SWM";
        e.extent = number;
        e.size = 1024;
        int off = number * 2048;
        ByteBuffer b = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        b.put(off, (byte)'M').put(off + 1, (byte)'S').put(off + 2, (byte)'W');
        b.put(off + 3, (byte)'I').put(off + 4, (byte)'M').putInt(off + 8, 208);
        b.put(off + 24, (byte)42).putShort(off + 40, (short)number).putShort(off + 42, (short)count);
        return e;
    }

    private void check(boolean expected, Iso9660.Entry... entries) throws IOException {
        try {
            SwmPreflight.validate(this, Arrays.asList(entries));
        } catch (IOException error) {
            if (expected) throw error;
            return;
        }
        if (!expected) throw new AssertionError("Invalid split set accepted");
    }

    public static void main(String[] args) throws IOException {
        SwmPreflightTest t = new SwmPreflightTest();
        Iso9660.Entry a = t.part(1, 3), b = t.part(2, 3), c = t.part(3, 3);
        t.check(true);
        t.check(true, c, a, b);
        t.check(false, a, b);
        t.check(false, b, c);
        t.check(false, a, c);
        t.check(false, a, b, b, c);
        t.check(false, a, t.part(2, 2), c);
        t.part(2, 3);
        t.data[4096 + 24]++;
        t.check(false, a, b, c);
        t.data[4096 + 24]--;
        t.data[4096] = 0;
        t.check(false, a, b, c);
        t.part(2, 3);
        b.path = "sources/install02.swm";
        t.check(false, a, b, c);
        b = t.part(2, 3);
        c.size = 2049;
        t.check(false, a, b, c);
        System.out.println("SwmPreflight tests passed");
    }
}
