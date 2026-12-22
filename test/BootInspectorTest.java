package com.ali.flasher;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.Arrays;

public final class BootInspectorTest {
    private static void put(byte[] data, int p, int value) {
        for (int i=0; i<4; i++) data[p+i] = (byte)(value >>> (i*8));
    }

    private static void check(boolean value) {
        if (!value) throw new AssertionError();
    }

    private static BootInspector.Result read(BootInspector inspector, final byte[] bytes) throws IOException {
        Iso9660.Entry file = new Iso9660.Entry();
        file.size = bytes.length;
        file.path = "EFI/BOOT/BOOTX64.EFI";
        return inspector.inspect(new Iso9660.Source() {
            public InputStream open() { return new ByteArrayInputStream(bytes); }
            public long size() { return bytes.length; }
            public String name() { return "test.iso"; }
        }, file);
    }

    public static void main(String[] args) throws Exception {
        BootInspector inspector = new BootInspector();
        for (boolean plus : new boolean[]{false,true}) {
            byte[] image = new byte[1024];
            int opt = 88, len = plus ? 240 : 224;
            put(image,0,0x5a4d);
            put(image,60,64);
            put(image,64,0x4550);
            put(image,70,1);
            put(image,84,len);
            put(image,opt,plus ? 0x20b : 0x10b);
            put(image,opt+60,512);
            put(image,opt+68,10);
            put(image,opt+len-132,16);
            put(image,opt+len+16,512);
            put(image,opt+len+20,512);
            BootInspector.Result first = read(inspector,image);
            check(!first.signaturePresent && !first.signatureValid);

            put(image,opt+64,123);
            check(read(inspector,image).sha256.equals(first.sha256));
            image[1023]++;
            check(!read(inspector,image).sha256.equals(first.sha256));
            try {
                read(inspector,Arrays.copyOf(image,1023));
                throw new AssertionError("truncated section");
            } catch (IOException expected) {}
        }
        if (args.length >= 1) {
            byte[] image = Files.readAllBytes(Paths.get(args[0]));
            BootInspector.Result real = read(inspector,image);
            if (!real.signatureValid) throw new AssertionError(real.signatureDetail);
            check(real.signaturePresent);
            if (args.length >= 2) check(real.sha256.equals(args[1]));
            image[40] ^= 1;
            BootInspector.Result damaged = read(inspector,image);
            check(!damaged.signatureValid && "Image SHA-256 mismatch".equals(damaged.signatureDetail));
            image[40] ^= 1;
            // Change the first signed messageDigest attribute without changing the PE hash.
            byte[] oid = {6,9,42,(byte)134,72,(byte)134,(byte)247,13,1,9,4,49,34,4,32};
            java.nio.ByteBuffer data = java.nio.ByteBuffer.wrap(image).order(java.nio.ByteOrder.LITTLE_ENDIAN);
            int opt = data.getInt(60)+24;
            int cert = data.getInt(opt+(data.getShort(opt)==0x20b ? 144 : 128));
            int pos = find(image,cert,oid);
            image[pos] ^= 1;
            damaged = read(inspector,image);
            check(!damaged.signatureValid && "Signed content SHA-256 mismatch".equals(damaged.signatureDetail));
            image[pos] ^= 1;
            // Locate rsaEncryption AlgorithmIdentifier followed by the encryptedDigest OCTET STRING.
            byte[] algorithm = {6,9,42,(byte)134,72,(byte)134,(byte)247,13,1,1,1,5,0,4};
            int signature = find(image,pos,algorithm);
            image[signature+7] ^= 1;
            damaged = read(inspector,image);
            check(!damaged.signatureValid && damaged.sha256.equals(real.sha256));
            System.out.println("Real EFI signature, image, attribute and signature mutations passed");
        }
        System.out.println("BootInspector tests passed");
    }

    private static int find(byte[] bytes, int start, byte[] pattern) {
        outer: for (int i=start; i<=bytes.length-pattern.length; i++) {
            for (int j=0; j<pattern.length; j++)
                if (bytes[i+j]!=pattern[j]) continue outer;
            return i+pattern.length;
        }
        throw new AssertionError("Missing signed fixture attribute");
    }
}
