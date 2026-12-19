package com.ali.flasher;

import java.io.IOException;
import java.io.InputStream;
import java.security.SecureRandom;
import java.util.Arrays;

import javax.crypto.Cipher;
import javax.crypto.CipherInputStream;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * PIN-derived encryption: PBKDF2-HMAC-SHA256 (210k iterations) + AES-256-GCM.
 * The PIN itself is never stored; only salt + a verifier hash for app lock.
 * Container format: "ALIPIN1\0" | salt16 | iv12 | iterations(int32 BE) |
 * plainSize(int64 BE) | AES-GCM ciphertext+tag.
 */
public class Crypto {
    public static final int ITERATIONS = 210000;
    private static final byte[] MAGIC = {'A', 'L', 'I', 'P', 'I', 'N', '1', 0};
    public static final int HEADER_SIZE = 8 + 16 + 12 + 4 + 8;

    public static byte[] randomBytes(int n) {
        byte[] b = new byte[n];
        new SecureRandom().nextBytes(b);
        return b;
    }

    public static byte[] deriveKey(char[] pin, byte[] salt, int iterations) throws Exception {
        PBEKeySpec spec = new PBEKeySpec(pin, salt, iterations, 256);
        SecretKeyFactory f = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256");
        return f.generateSecret(spec).getEncoded();
    }

    /** Verifier stored for app lock: PBKDF2(pin, salt) hex. PIN never stored. */
    public static String verifier(char[] pin, byte[] salt) throws Exception {
        return FlashEngine.hex(deriveKey(pin, salt, ITERATIONS));
    }

    public static boolean checkVerifier(char[] pin, byte[] salt, String expectedHex)
            throws Exception {
        String actual = verifier(pin, salt);
        return java.security.MessageDigest.isEqual(
                actual.getBytes("UTF-8"), expectedHex.getBytes("UTF-8"));
    }

    /** Encrypting stream wrapper; total size = HEADER_SIZE + plain + 16 (tag). */
    public static class EncryptingStream extends InputStream {
        private final byte[] header;
        private int headerPos = 0;
        private final CipherInputStream cipherIn;
        public final long totalSize;

        public EncryptingStream(InputStream plain, long plainSize, char[] pin) throws Exception {
            byte[] salt = randomBytes(16);
            byte[] iv = randomBytes(12);
            byte[] key = deriveKey(pin, salt, ITERATIONS);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"),
                    new GCMParameterSpec(128, iv));
            Arrays.fill(key, (byte) 0);
            header = new byte[HEADER_SIZE];
            System.arraycopy(MAGIC, 0, header, 0, 8);
            System.arraycopy(salt, 0, header, 8, 16);
            System.arraycopy(iv, 0, header, 24, 12);
            putInt(header, 36, ITERATIONS);
            putLong(header, 40, plainSize);
            cipherIn = new CipherInputStream(plain, cipher);
            totalSize = HEADER_SIZE + plainSize + 16;
        }

        @Override public int read() throws IOException {
            byte[] one = new byte[1];
            int n = read(one, 0, 1);
            return n < 0 ? -1 : one[0] & 0xFF;
        }

        @Override public int read(byte[] b, int off, int len) throws IOException {
            if (headerPos < header.length) {
                int n = Math.min(len, header.length - headerPos);
                System.arraycopy(header, headerPos, b, off, n);
                headerPos += n;
                return n;
            }
            return cipherIn.read(b, off, len);
        }

        @Override public void close() throws IOException { cipherIn.close(); }
    }

    /** Decrypting stream; throws on wrong PIN when the GCM tag is checked. */
    public static InputStream decryptingStream(InputStream in, char[] pin) throws Exception {
        byte[] header = new byte[HEADER_SIZE];
        int got = 0;
        while (got < HEADER_SIZE) {
            int r = in.read(header, got, HEADER_SIZE - got);
            if (r < 0) throw new IOException("not an encrypted file (too small)");
            got += r;
        }
        for (int i = 0; i < 8; i++)
            if (header[i] != MAGIC[i]) throw new IOException("not an ALIPIN encrypted file");
        byte[] salt = Arrays.copyOfRange(header, 8, 24);
        byte[] iv = Arrays.copyOfRange(header, 24, 36);
        int iterations = getInt(header, 36);
        byte[] key = deriveKey(pin, salt, iterations);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"),
                new GCMParameterSpec(128, iv));
        Arrays.fill(key, (byte) 0);
        return new CipherInputStream(in, cipher);
    }

    private static void putInt(byte[] b, int o, int v) {
        b[o] = (byte) (v >> 24); b[o + 1] = (byte) (v >> 16);
        b[o + 2] = (byte) (v >> 8); b[o + 3] = (byte) v;
    }
    private static void putLong(byte[] b, int o, long v) {
        for (int i = 7; i >= 0; i--) { b[o + i] = (byte) v; v >>= 8; }
    }
    private static int getInt(byte[] b, int o) {
        return ((b[o] & 0xFF) << 24) | ((b[o + 1] & 0xFF) << 16)
                | ((b[o + 2] & 0xFF) << 8) | (b[o + 3] & 0xFF);
    }
}
