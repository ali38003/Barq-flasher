package com.ali.flasher;

import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

import java.util.Map;
import java.util.TreeMap;

/** Offline PE/COFF inspection. Signature validity does not imply device trust. */
public final class BootInspector {
    private static final int MAX_IMAGE_BYTES = 32 * 1024 * 1024;

    public static final class Result {
        public final boolean signaturePresent, signatureValid;
        public final String sha256, signatureDetail;
        private Result(boolean present, boolean valid, String hash, String detail) {
            signaturePresent = present;
            signatureValid = valid;
            sha256 = hash;
            signatureDetail = detail;
        }
    }
    private static String hex(byte[] b, int start, int length) {
        StringBuilder out = new StringBuilder(length * 2);
        for (int i = start; i < start + length; i++) {
            out.append(Character.forDigit((b[i] & 255) >>> 4, 16));
            out.append(Character.forDigit(b[i] & 15, 16));
        }
        return out.toString();
    }

    private static void require(boolean ok, String what) throws IOException {
        if (!ok) throw new IOException("Invalid or unsupported " + what);
    }

    private static int u16(byte[] b, int p) {
        return (b[p] & 255) | ((b[p+1] & 255) << 8);
    }

    private static int size(byte[] b, int p) throws IOException {
        int n = u16(b, p) | (u16(b, p+2) << 16);
        require(n >= 0, "size or offset");
        return n;
    }

    public Result inspect(Iso9660.Source src, Iso9660.Entry file) throws IOException {
        require(!file.dir && file.size >= 64 && file.size <= MAX_IMAGE_BYTES, "EFI image size");
        byte[] image = new byte[(int)file.size];
        try (InputStream in = Iso9660.openEntry(src, file)) {
            for (int p = 0; p < image.length;) {
                int n = in.read(image, p, image.length - p);
                require(n > 0, "truncated EFI image");
                p += n;
            }
        }
        return inspect(image);
    }

    Result inspect(byte[] b) throws IOException {
        require(b.length >= 64 && b.length <= MAX_IMAGE_BYTES && u16(b,0) == 0x5a4d, "EFI DOS header");
        int pe = size(b,60);
        require(pe >= 64 && pe <= b.length - 24 && size(b,pe) == 0x4550, "PE header");
        int count = u16(b,pe+6), optLength = u16(b,pe+20), opt = pe+24;
        require(count > 0 && count <= 96 && optLength >= 96 && optLength <= b.length-opt,
                "PE optional header");
        int magic = u16(b,opt);
        require(magic == 0x10b || magic == 0x20b, "PE magic");
        int dirs = magic == 0x10b ? 96 : 112;
        // 10-12 are UEFI images. Windows boot applications like bootmgr.efi use 16.
        int subsystem = u16(b,opt+68);
        require(optLength >= dirs && ((subsystem >= 10 && subsystem <= 12) || subsystem == 16),
                "EFI subsystem");
        int dirCount = size(b,opt+dirs-4);
        require(dirCount <= (optLength-dirs)/8, "PE data directories");
        int table = opt + optLength, headers = size(b,opt+60);
        require(headers <= b.length && headers - table >= count*40, "section headers");
        MessageDigest digest;
        try { digest = MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException e) { throw new AssertionError(e); }
        digest.update(b, 0, opt+64); // skip CheckSum
        int cursor = opt+68, end = b.length;
        int certificates = -1;
        if (dirCount > 4) {
            int cert = opt + dirs + 4*8;
            digest.update(b, cursor, cert-cursor);
            cursor = cert + 8;
            int offset = size(b,cert), length = size(b,cert+4);
            if (offset != 0 || length != 0) {
                require(offset >= headers && offset % 8 == 0 && length >= 8
                        && length == b.length-offset, "PE certificate table");
                end = certificates = offset;
                for (int p = offset; p < b.length;) {
                    require(b.length-p >= 8, "WIN_CERTIFICATE");
                    int n = size(b,p);
                    require(n >= 8 && n <= b.length-p && ((n+7)&~7) <= b.length-p,
                            "WIN_CERTIFICATE size");
                    p += (n+7)&~7;
                }
            }
        }
        digest.update(b, cursor, headers-cursor);
        TreeMap<Integer,Integer> sections = new TreeMap<Integer,Integer>();
        for (int i = 0; i < count; i++) {
            int record = table + i*40, length = size(b,record+16);
            if (length == 0) continue;
            int start = size(b,record+20);
            require(start >= headers && start <= end-length && sections.put(start,length) == null,
                    "PE section");
        }
        require(!sections.isEmpty(), "empty PE image");
        int previous = headers, hashed = headers;
        for (Map.Entry<Integer,Integer> section : sections.entrySet()) {
            int start = section.getKey(), length = section.getValue();
            require(start == previous, "non-contiguous PE sections");
            digest.update(b,start,length);
            previous = start+length;
            hashed += length;
        }
        // Authenticode defines this offset as SizeOfHeaders + sum(SizeOfRawData).
        digest.update(b,hashed,end-hashed);
        byte[] imageDigest = digest.digest();
        String hash = hex(imageDigest,0,32);
        if (certificates < 0) return new Result(false,false,hash,"Unsigned");
        String detail = "Unsupported WIN_CERTIFICATE type";
        for (int p = certificates; p < b.length;) {
            int n = size(b,p);
            if (u16(b,p+6) == 2 && u16(b,p+4) == 0x200) {
                try {
                    BootSignature.verify(b,p+8,n-8,imageDigest);
                    return new Result(true,true,hash,"SHA-256 / RSA verified locally");
                } catch (IOException e) {
                    detail = e.getMessage();
                } catch (java.security.GeneralSecurityException | IllegalArgumentException e) {
                    detail = "Invalid signer certificate or signature";
                }
            }
            p += (n+7)&~7;
        }
        return new Result(true,false,hash,detail);
    }
}
