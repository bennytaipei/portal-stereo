package app.portal.stereo;

import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * 100% pure-Java RFC cryptography for AirPlay 2 HomeKit Transient Pairing (PIN 3939):
 * - TLV8 parser & encoder
 * - SRP-6a (RFC 5054 3072-bit group, SHA-512, g=5)
 * - HKDF-SHA512 (RFC 5869)
 * - ChaCha20-Poly1305 AEAD (RFC 8439)
 * Zero external dependencies, zero proprietary keys.
 */
final class HapCrypto {
    // RFC 5054 3072-bit SRP safe prime N (384 bytes)
    private static final String SRP_N_HEX =
            "FFFFFFFFFFFFFFFFC90FDAA22168C234C4C6628B80DC1CD129024E08"
            + "8A67CC74020BBEA63B139B22514A08798E3404DDEF9519B3CD3A431B"
            + "302B0A6DF25F14374FE1356D6D51C245E485B576625E7EC6F44C42E9"
            + "A637ED6B0BFF5CB6F406B7EDEE386BFB5A899FA5AE9F24117C4B1FE6"
            + "49286651ECE45B3DC2007CB8A163BF0598DA48361C55D39A69163FA8"
            + "FD24CF5F83655D23DCA3AD961C62F356208552BB9ED529077096966D"
            + "670C354E4ABC9804F1746C08CA18217C32905E462E36CE3BE39E772C"
            + "180E86039B2783A2EC07A28FB5C55DF06F4C52C9DE2BCBF695581718"
            + "3995497CEA956AE515D2261898FA051015728E5A8AAAC42DAD33170D"
            + "04507A33A85521ABDF1CBA64ECFB850458DBEF0A8AEA71575D060C7D"
            + "B3970F85A6E1E4C7ABF5AE8CDB0933D71E8C94E04A25619DCEE3D226"
            + "1AD2EE6BF12FFA06D98A0864D87602733EC86A64521F2B18177B200C"
            + "BBE117577A615D6C770988C0BAD946E208E24FA074E5AB3143DB5BFC"
            + "E0FD108E4B82D120A93AD2CAFFFFFFFFFFFFFFFF";
    private static final BigInteger SRP_N = new BigInteger(SRP_N_HEX, 16);
    private static final BigInteger SRP_G = BigInteger.valueOf(5);
    private static final int SRP_N_LEN = 384;

    static final int TLV_METHOD = 0x00;
    static final int TLV_IDENTIFIER = 0x01;
    static final int TLV_SALT = 0x02;
    static final int TLV_PUBLIC_KEY = 0x03;
    static final int TLV_PROOF = 0x04;
    static final int TLV_ENCRYPTED_DATA = 0x05;
    static final int TLV_STATE = 0x06;
    static final int TLV_ERROR = 0x07;
    static final int TLV_FLAGS = 0x13;

    // MARK: - TLV8

    static Map<Integer, byte[]> decodeTlv8(byte[] data) {
        Map<Integer, byte[]> map = new LinkedHashMap<>();
        if (data == null) return map;
        int i = 0;
        while (i + 2 <= data.length) {
            int t = data[i] & 0xFF;
            int l = data[i + 1] & 0xFF;
            i += 2;
            if (i + l > data.length) break;
            byte[] chunk = Arrays.copyOfRange(data, i, i + l);
            i += l;
            byte[] prev = map.get(t);
            if (prev == null) {
                map.put(t, chunk);
            } else {
                byte[] merged = new byte[prev.length + chunk.length];
                System.arraycopy(prev, 0, merged, 0, prev.length);
                System.arraycopy(chunk, 0, merged, prev.length, chunk.length);
                map.put(t, merged);
            }
        }
        return map;
    }

    static byte[] encodeTlv8(Map<Integer, byte[]> items) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (Map.Entry<Integer, byte[]> e : items.entrySet()) {
            int t = e.getKey() & 0xFF;
            byte[] v = e.getValue();
            if (v == null || v.length == 0) {
                out.write(t);
                out.write(0);
            } else {
                int off = 0;
                while (off < v.length) {
                    int n = Math.min(255, v.length - off);
                    out.write(t);
                    out.write(n);
                    out.write(v, off, n);
                    off += n;
                }
            }
        }
        return out.toByteArray();
    }

    // MARK: - SHA-512 & HKDF-SHA512

    static byte[] sha512(byte[]... parts) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-512");
            for (byte[] p : parts) md.update(p);
            return md.digest();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    static byte[] hkdfSha512(byte[] ikm, byte[] salt, byte[] info, int outLen) {
        try {
            Mac mac = Mac.getInstance("HmacSHA512");
            mac.init(new SecretKeySpec(salt, "HmacSHA512"));
            byte[] prk = mac.doFinal(ikm);

            ByteArrayOutputStream okm = new ByteArrayOutputStream();
            byte[] t = new byte[0];
            int counter = 1;
            while (okm.size() < outLen) {
                mac.init(new SecretKeySpec(prk, "HmacSHA512"));
                mac.update(t);
                mac.update(info);
                mac.update((byte) counter);
                t = mac.doFinal();
                okm.write(t, 0, Math.min(t.length, outLen - okm.size()));
                counter++;
            }
            return okm.toByteArray();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static byte[] padBigInt(BigInteger v, int len) {
        byte[] raw = v.toByteArray();
        byte[] out = new byte[len];
        if (raw.length == len) return raw;
        if (raw.length > len) {
            System.arraycopy(raw, raw.length - len, out, 0, len);
        } else {
            System.arraycopy(raw, 0, out, len - raw.length, raw.length);
        }
        return out;
    }

    // MARK: - SRP-6a Server (HomeKit Pair-Setup M1..M4 with PIN "3939")

    static final class SrpServer {
        final byte[] salt = new byte[16];
        private final BigInteger v;
        private final BigInteger b;
        final BigInteger B;
        private final String username = "Pair-Setup";
        byte[] sessionKey; // 64-byte K

        SrpServer(String pin) {
            SecureRandom rng = new SecureRandom();
            rng.nextBytes(salt);
            byte[] userPass = (username + ":" + pin).getBytes(StandardCharsets.UTF_8);
            byte[] xBytes = sha512(salt, sha512(userPass));
            BigInteger x = new BigInteger(1, xBytes);
            this.v = SRP_G.modPow(x, SRP_N);

            byte[] bBytes = new byte[32];
            rng.nextBytes(bBytes);
            this.b = new BigInteger(1, bBytes);

            byte[] kBytes = sha512(padBigInt(SRP_N, SRP_N_LEN), padBigInt(SRP_G, SRP_N_LEN));
            BigInteger k = new BigInteger(1, kBytes);

            // B = (k*v + g^b) mod N
            this.B = k.multiply(v).add(SRP_G.modPow(b, SRP_N)).mod(SRP_N);
        }

        byte[] getPublicB() {
            return padBigInt(B, SRP_N_LEN);
        }

        /**
         * Verifies client public key A and client proof M1.
         * Returns server proof M2 (64 bytes) on success, or null on auth failure.
         */
        byte[] verifyClient(byte[] clientABytes, byte[] clientM1) {
            BigInteger A = new BigInteger(1, clientABytes);
            if (A.mod(SRP_N).equals(BigInteger.ZERO)) return null;

            byte[] padA = padBigInt(A, SRP_N_LEN);
            byte[] padB = padBigInt(B, SRP_N_LEN);
            BigInteger u = new BigInteger(1, sha512(padA, padB));

            // S = (A * v^u)^b mod N
            BigInteger S = A.multiply(v.modPow(u, SRP_N)).mod(SRP_N).modPow(b, SRP_N);
            this.sessionKey = sha512(padBigInt(S, SRP_N_LEN));

            byte[] hN = sha512(padBigInt(SRP_N, SRP_N_LEN));
            byte[] hG = sha512(new byte[]{5});
            byte[] hNxorG = new byte[64];
            for (int i = 0; i < 64; i++) hNxorG[i] = (byte) (hN[i] ^ hG[i]);
            byte[] hU = sha512(username.getBytes(StandardCharsets.UTF_8));

            byte[] expectedM1 = sha512(hNxorG, hU, salt, padA, padB, sessionKey);
            if (!MessageDigest.isEqual(expectedM1, clientM1)) {
                return null;
            }
            return sha512(padA, clientM1, sessionKey);
        }
    }

    // MARK: - ChaCha20-Poly1305 AEAD (RFC 8439, pure Java)

    private static int rotl32(int v, int c) {
        return (v << c) | (v >>> (32 - c));
    }

    private static int le32(byte[] b, int off) {
        return (b[off] & 0xFF)
                | ((b[off + 1] & 0xFF) << 8)
                | ((b[off + 2] & 0xFF) << 16)
                | ((b[off + 3] & 0xFF) << 24);
    }

    private static void putLe32(byte[] b, int off, int v) {
        b[off] = (byte) (v & 0xFF);
        b[off + 1] = (byte) ((v >>> 8) & 0xFF);
        b[off + 2] = (byte) ((v >>> 16) & 0xFF);
        b[off + 3] = (byte) ((v >>> 24) & 0xFF);
    }

    private static void putLe64(byte[] b, int off, long v) {
        putLe32(b, off, (int) (v & 0xFFFFFFFFL));
        putLe32(b, off + 4, (int) ((v >>> 32) & 0xFFFFFFFFL));
    }

    private static void qr(int[] x, int a, int b, int c, int d) {
        x[a] += x[b]; x[d] = rotl32(x[d] ^ x[a], 16);
        x[c] += x[d]; x[b] = rotl32(x[b] ^ x[c], 12);
        x[a] += x[b]; x[d] = rotl32(x[d] ^ x[a], 8);
        x[c] += x[d]; x[b] = rotl32(x[b] ^ x[c], 7);
    }

    private static void chacha20Block(byte[] key, int counter, byte[] nonce12, byte[] out64) {
        int[] s = new int[16];
        s[0] = 0x61707865; s[1] = 0x3320646e; s[2] = 0x79622d32; s[3] = 0x6b206574;
        for (int i = 0; i < 8; i++) s[4 + i] = le32(key, i * 4);
        s[12] = counter;
        s[13] = le32(nonce12, 0);
        s[14] = le32(nonce12, 4);
        s[15] = le32(nonce12, 8);

        int[] w = s.clone();
        for (int i = 0; i < 10; i++) {
            qr(w, 0, 4, 8, 12); qr(w, 1, 5, 9, 13); qr(w, 2, 6, 10, 14); qr(w, 3, 7, 11, 15);
            qr(w, 0, 5, 10, 15); qr(w, 1, 6, 11, 12); qr(w, 2, 7, 8, 13); qr(w, 3, 4, 9, 14);
        }
        for (int i = 0; i < 16; i++) putLe32(out64, i * 4, w[i] + s[i]);
    }

    private static void chacha20Xor(byte[] key, int initCounter, byte[] nonce12,
                                    byte[] in, int inOff, byte[] out, int outOff, int len) {
        byte[] block = new byte[64];
        int ctr = initCounter;
        int pos = 0;
        while (pos < len) {
            chacha20Block(key, ctr++, nonce12, block);
            int n = Math.min(64, len - pos);
            for (int i = 0; i < n; i++) {
                out[outOff + pos + i] = (byte) (in[inOff + pos + i] ^ block[i]);
            }
            pos += n;
        }
    }

    private static final BigInteger POLY_P = BigInteger.ONE.shiftLeft(130).subtract(BigInteger.valueOf(5));

    private static BigInteger leBytesToBigInt(byte[] b, int off, int len) {
        byte[] rev = new byte[len + 1];
        for (int i = 0; i < len; i++) {
            rev[len - i] = b[off + i];
        }
        return new BigInteger(rev);
    }

    private static byte[] poly1305Tag(byte[] otk32, byte[] aad, int aadOff, int aadLen,
                                      byte[] ct, int ctOff, int ctLen) {
        byte[] rBytes = Arrays.copyOfRange(otk32, 0, 16);
        rBytes[3] &= 15; rBytes[7] &= 15; rBytes[11] &= 15; rBytes[15] &= 15;
        rBytes[4] &= (byte) 252; rBytes[8] &= (byte) 252; rBytes[12] &= (byte) 252;
        BigInteger r = leBytesToBigInt(rBytes, 0, 16);
        BigInteger s = leBytesToBigInt(otk32, 16, 16);

        ByteArrayOutputStream macData = new ByteArrayOutputStream(aadLen + ctLen + 48);
        if (aadLen > 0) {
            macData.write(aad, aadOff, aadLen);
            int pad = (16 - (aadLen & 15)) & 15;
            for (int i = 0; i < pad; i++) macData.write(0);
        }
        if (ctLen > 0) {
            macData.write(ct, ctOff, ctLen);
            int pad = (16 - (ctLen & 15)) & 15;
            for (int i = 0; i < pad; i++) macData.write(0);
        }
        byte[] lens = new byte[16];
        putLe64(lens, 0, aadLen);
        putLe64(lens, 8, ctLen);
        macData.write(lens, 0, 16);

        byte[] msg = macData.toByteArray();
        BigInteger acc = BigInteger.ZERO;
        byte[] blk = new byte[17];
        for (int off = 0; off < msg.length; off += 16) {
            int n = Math.min(16, msg.length - off);
            Arrays.fill(blk, (byte) 0);
            System.arraycopy(msg, off, blk, 0, n);
            blk[n] = 1;
            acc = acc.add(leBytesToBigInt(blk, 0, n + 1)).multiply(r).mod(POLY_P);
        }
        acc = acc.add(s);
        byte[] tag = new byte[16];
        for (int i = 0; i < 16; i++) {
            tag[i] = acc.shiftRight(i * 8).byteValue();
        }
        return tag;
    }

    static byte[] makeHapNonce(long counter) {
        byte[] n = new byte[12];
        putLe64(n, 4, counter);
        return n;
    }

    static byte[] chacha20Poly1305Encrypt(byte[] key32, byte[] nonce12, byte[] aad, byte[] pt, int ptOff, int ptLen) {
        byte[] otk = new byte[64];
        chacha20Block(key32, 0, nonce12, otk);
        byte[] out = new byte[ptLen + 16];
        chacha20Xor(key32, 1, nonce12, pt, ptOff, out, 0, ptLen);
        byte[] tag = poly1305Tag(otk, aad, 0, aad != null ? aad.length : 0, out, 0, ptLen);
        System.arraycopy(tag, 0, out, ptLen, 16);
        return out;
    }

    static byte[] chacha20Poly1305Decrypt(byte[] key32, byte[] nonce12, byte[] aad, int aadOff, int aadLen,
                                          byte[] ct, int ctOff, int ctLen, byte[] tag, int tagOff) {
        byte[] otk = new byte[64];
        chacha20Block(key32, 0, nonce12, otk);
        byte[] expected = poly1305Tag(otk, aad, aadOff, aadLen, ct, ctOff, ctLen);
        int diff = 0;
        for (int i = 0; i < 16; i++) diff |= (expected[i] ^ tag[tagOff + i]);
        if (diff != 0) return null;
        byte[] pt = new byte[ctLen];
        chacha20Xor(key32, 1, nonce12, ct, ctOff, pt, 0, ctLen);
        return pt;
    }
}
