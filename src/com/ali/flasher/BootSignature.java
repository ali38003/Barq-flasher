package com.ali.flasher;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.Signature;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import javax.security.auth.x500.X500Principal;

/**
 * Narrow Authenticode profile: DER-encoded PKCS#7, SHA-256 and RSA PKCS#1 v1.5.
 * Only verifies the primary signer against its embedded certificate. No chain,
 * device policy, timestamp or revocation decisions are made here.
 */
final class BootSignature {
    private static final String SHA256 = "608648016503040201";
    private static final String INDIRECT = "2b060104018237020104";

    private static void check(boolean valid, String error) throws IOException {
        if (!valid) throw new IOException(error);
    }

    // Definite-length DER, with explicit parent bounds and no recursive traversal.
    private static final class Reader {
        final byte[] bytes;
        final int start, value, end;
        int pos;

        Reader(byte[] b, int start, int value, int end) {
            bytes = b;
            this.start = start;
            this.value = pos = value;
            this.end = end;
        }

        int tag() { return pos < end ? bytes[pos] & 255 : -1; }

        Reader take(int type) throws IOException {
            check(type >= 0 && tag() == type && end-pos >= 2, "Malformed PKCS#7 field");
            int first = pos++;
            int length = bytes[pos++] & 255;
            if (length >= 128) {
                int count = length & 127;
                check(count > 0 && count <= 4 && count <= end-pos && bytes[pos] != 0,
                        "Invalid DER length");
                length = 0;
                while (count-- > 0) length = (length << 8) | (bytes[pos++] & 255);
                check(length >= 128, "Invalid DER length");
            }
            check(length <= end-pos, "Truncated DER field");
            Reader field = new Reader(bytes,first,pos,pos+length);
            pos += length;
            return field;
        }

        Reader only(int type) throws IOException {
            Reader child = take(type);
            check(pos == end, "Unexpected PKCS#7 fields");
            return child;
        }

        byte[] encoded() { return Arrays.copyOfRange(bytes,start,end); }
        byte[] data() { return Arrays.copyOfRange(bytes,value,end); }

        String oid() throws IOException {
            Reader oid = take(6);
            check(oid.end-oid.value <= 64, "Invalid OID");
            StringBuilder id = new StringBuilder();
            for (byte b : oid.data()) {
                id.append(Character.forDigit((b & 255) >>> 4,16));
                id.append(Character.forDigit(b & 15,16));
            }
            return id.toString();
        }

        void algorithm(String id) throws IOException {
            check(id.equals(oid()), "Unsupported Authenticode digest");
            if (pos < end) check(only(5).data().length == 0, "Invalid algorithm parameters");
        }
    }

    static void verify(byte[] pe, int offset, int length, byte[] imageHash)
            throws IOException, GeneralSecurityException {
        check(length <= 4*1024*1024, "Oversized PKCS#7");
        Reader envelope = new Reader(pe,offset,offset,offset+length);
        Reader content = envelope.take(48);
        while (envelope.pos < envelope.end)
            check(pe[envelope.pos++] == 0, "Invalid PKCS#7 padding");
        check("2a864886f70d010702".equals(content.oid()), "Expected SignedData");
        Reader signed = content.only(160).only(48);
        signed.take(2);
        signed.take(49).only(48).algorithm(SHA256);
        Reader info = signed.take(48);
        check(INDIRECT.equals(info.oid()), "Unsupported Authenticode content");
        Reader indirect = info.only(160).only(48);
        Reader image = indirect.take(48);
        check("2b06010401823702010f".equals(image.oid()), "Expected PE image data");
        Reader digest = indirect.only(48);
        digest.take(48).algorithm(SHA256);
        check(MessageDigest.isEqual(imageHash,digest.only(4).data()), "Image SHA-256 mismatch");
        // PKCS#7 Authenticode hashes the contents of SpcIndirectDataContent,
        // excluding the outer SEQUENCE tag and length.
        byte[] contentHash = MessageDigest.getInstance("SHA-256").digest(indirect.data());
        Reader certs = signed.take(160);
        if (signed.tag() == 161) signed.take(161);
        Reader signer = signed.only(49).only(48);
        signer.take(2);
        Reader id = signer.take(48);
        X500Principal issuer = new X500Principal(id.take(48).encoded());
        byte[] serialBytes = id.only(2).data();
        check(serialBytes.length > 0 && serialBytes.length <= 32, "Invalid signer serial");
        BigInteger serial = new BigInteger(serialBytes);
        signer.take(48).algorithm(SHA256);
        Reader attributes = signer.take(160);
        boolean foundType = false, foundDigest = false;
        while (attributes.pos < attributes.end) {
            Reader field = attributes.take(48);
            String oid = field.oid();
            Reader values = field.only(49);
            if ("2a864886f70d010903".equals(oid)) {
                check(!foundType && INDIRECT.equals(values.oid()) && values.pos == values.end,
                        "Invalid signed content type");
                foundType = true;
            } else if ("2a864886f70d010904".equals(oid)) {
                check(!foundDigest && MessageDigest.isEqual(contentHash,values.only(4).data()),
                        "Signed content SHA-256 mismatch");
                foundDigest = true;
            }
        }
        check(foundType && foundDigest, "Missing signed attributes");
        Reader algorithm = signer.take(48);
        String rsa = algorithm.oid();
        check("2a864886f70d010101".equals(rsa) || "2a864886f70d01010b".equals(rsa),
                "Unsupported signature algorithm");
        if (algorithm.tag() >= 0)
            check(algorithm.only(5).data().length == 0, "Unsupported RSA parameters");
        byte[] signature = signer.take(4).data();
        if (signer.tag() >= 0) signer.only(161);
        CertificateFactory factory = CertificateFactory.getInstance("X.509");
        while (certs.pos < certs.end) {
            Reader item = certs.take(48);
            X509Certificate cert = (X509Certificate)factory.generateCertificate(
                    new ByteArrayInputStream(pe,item.start,item.end-item.start));
            if (!serial.equals(cert.getSerialNumber()) || !issuer.equals(cert.getIssuerX500Principal()))
                continue;
            Signature verifier = Signature.getInstance("SHA256withRSA");
            verifier.initVerify(cert.getPublicKey());
            // The signature covers a SET OF, not the implicit context-specific tag.
            byte[] encoded = attributes.encoded();
            encoded[0] = 49;
            verifier.update(encoded);
            check(verifier.verify(signature), "Invalid RSA signature");
            return;
        }
        throw new IOException("Signer certificate missing");
    }
}
