package com.brommander.bridge;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;

/**
 * Cryptography for the online pod protocol ("direct IP + invite code").
 *
 * <p>The host's bridge creates a random 32-byte room key. The invite code the
 * host shares carries the room id and that key (it is the secret: anyone with
 * the code can ask to join). After the plaintext WebSocket connect, client and
 * server run a one-round mutual HMAC-SHA256 proof and derive per-connection
 * directional keys from the room key and both nonces. Every later frame is an
 * AES-256-CBC + HMAC-SHA256 (encrypt-then-MAC) envelope carrying a sequence
 * number, so game state, hands and decisions never travel in clear text and
 * replayed or reordered frames are rejected. The same construction is
 * implemented in GDScript in godot/scripts/bridge/PodCrypto.gd.</p>
 *
 * Envelope bytes: seq(4, big-endian) || iv(16) || ciphertext (PKCS#7 padded) || mac(32).
 * MAC = HMAC-SHA256(macKey, seq || iv || ciphertext). Frames on the wire are
 * the text "brm1." + base64url(envelope).
 */
public final class PodCrypto {

    public static final String PREFIX = "brm1.";
    public static final int KEY_LEN = 32;
    public static final int NONCE_LEN = 16;
    public static final int IV_LEN = 16;
    public static final int TAG_LEN = 32;
    public static final int MIN_ENVELOPE = 4 + IV_LEN + TAG_LEN;

    private static final SecureRandom RANDOM = new SecureRandom();

    private PodCrypto() {
    }

    /** Per-connection directional keys plus the session nonces. */
    public static final class SessionKeys {
        public final byte[] c2sEnc;
        public final byte[] c2sMac;
        public final byte[] s2cEnc;
        public final byte[] s2cMac;

        SessionKeys(byte[] c2sEnc, byte[] c2sMac, byte[] s2cEnc, byte[] s2cMac) {
            this.c2sEnc = c2sEnc;
            this.c2sMac = c2sMac;
            this.s2cEnc = s2cEnc;
            this.s2cMac = s2cMac;
        }
    }

    public static byte[] randomBytes(int n) {
        byte[] b = new byte[n];
        RANDOM.nextBytes(b);
        return b;
    }

    public static String randomHex(int bytes) {
        byte[] b = randomBytes(bytes);
        StringBuilder sb = new StringBuilder();
        for (byte x : b) {
            sb.append(Character.forDigit((x >> 4) & 0xF, 16)).append(Character.forDigit(x & 0xF, 16));
        }
        return sb.toString();
    }

    public static String b64u(byte[] b) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    public static byte[] b64uDecode(String s) {
        return Base64.getUrlDecoder().decode(s.trim());
    }

    public static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    public static byte[] hmacSha256(byte[] key, byte[] data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(data);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 unavailable", e);
        }
    }

    public static byte[] hmac(byte[] key, String text) {
        return hmacSha256(key, utf8(text));
    }

    /** Client proves knowledge of the room key: HMAC(roomKey, "brm1-auth|roomId|cnonce"). */
    public static byte[] clientProof(byte[] roomKey, String roomId, byte[] cnonce) {
        return hmac(roomKey, "brm1-auth|" + roomId + "|" + b64u(cnonce));
    }

    /** Server proves it also holds the room key (and saw the same client nonce). */
    public static byte[] serverProof(byte[] roomKey, String roomId, byte[] cnonce, byte[] snonce) {
        return hmac(roomKey, "brm1-server|" + roomId + "|" + b64u(cnonce) + "|" + b64u(snonce));
    }

    public static SessionKeys deriveKeys(byte[] roomKey, byte[] cnonce, byte[] snonce) {
        String tail = "|" + b64u(cnonce) + "|" + b64u(snonce);
        return new SessionKeys(
                hmac(roomKey, "brm1-c2s-enc" + tail),
                hmac(roomKey, "brm1-c2s-mac" + tail),
                hmac(roomKey, "brm1-s2c-enc" + tail),
                hmac(roomKey, "brm1-s2c-mac" + tail)
        );
    }

    private static byte[] pkcs7Pad(byte[] in) {
        int pad = 16 - (in.length % 16);
        byte[] out = new byte[in.length + pad];
        System.arraycopy(in, 0, out, 0, in.length);
        for (int i = in.length; i < out.length; i++) {
            out[i] = (byte) pad;
        }
        return out;
    }

    private static byte[] pkcs7Unpad(byte[] padded) throws GeneralSecurityException {
        if (padded.length == 0 || padded.length % 16 != 0) {
            throw new GeneralSecurityException("bad padded length");
        }
        int pad = padded[padded.length - 1] & 0xFF;
        if (pad < 1 || pad > 16 || pad > padded.length) {
            throw new GeneralSecurityException("bad padding");
        }
        for (int i = padded.length - pad; i < padded.length; i++) {
            if ((padded[i] & 0xFF) != pad) {
                throw new GeneralSecurityException("bad padding");
            }
        }
        byte[] out = new byte[padded.length - pad];
        System.arraycopy(padded, 0, out, 0, out.length);
        return out;
    }

    /** Seals plaintext with an explicit IV (deterministic; tests and vectors). */
    public static byte[] seal(byte[] encKey, byte[] macKey, long seq, byte[] iv, byte[] plaintext) {
        if (iv == null || iv.length != IV_LEN) {
            throw new IllegalArgumentException("IV must be " + IV_LEN + " bytes");
        }
        try {
            Cipher cipher = Cipher.getInstance("AES/CBC/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(encKey, "AES"), new IvParameterSpec(iv));
            byte[] ct = cipher.doFinal(pkcs7Pad(plaintext));
            ByteBuffer head = ByteBuffer.allocate(4 + IV_LEN + ct.length);
            head.putInt((int) seq);
            head.put(iv);
            head.put(ct);
            byte[] body = head.array();
            byte[] tag = hmacSha256(macKey, body);
            byte[] out = new byte[body.length + TAG_LEN];
            System.arraycopy(body, 0, out, 0, body.length);
            System.arraycopy(tag, 0, out, body.length, TAG_LEN);
            return out;
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("AES-CBC seal failed", e);
        }
    }

    /** Seals with a fresh random IV. */
    public static byte[] seal(byte[] encKey, byte[] macKey, long seq, byte[] plaintext) {
        return seal(encKey, macKey, seq, randomBytes(IV_LEN), plaintext);
    }

    /**
     * Verifies and opens an envelope. The sequence number must equal
     * expectedSeq (no gaps, no repeats, in order).
     */
    public static byte[] open(byte[] encKey, byte[] macKey, long expectedSeq, byte[] envelope)
            throws GeneralSecurityException {
        if (envelope == null || envelope.length < MIN_ENVELOPE) {
            throw new GeneralSecurityException("envelope too short");
        }
        int bodyLen = envelope.length - TAG_LEN;
        byte[] body = new byte[bodyLen];
        System.arraycopy(envelope, 0, body, 0, bodyLen);
        byte[] tag = new byte[TAG_LEN];
        System.arraycopy(envelope, bodyLen, tag, 0, TAG_LEN);
        byte[] expectedTag = hmacSha256(macKey, body);
        if (!MessageDigest.isEqual(expectedTag, tag)) {
            throw new GeneralSecurityException("bad MAC");
        }
        long seq = ByteBuffer.wrap(body, 0, 4).getInt() & 0xFFFFFFFFL;
        if (seq != expectedSeq) {
            throw new GeneralSecurityException("bad sequence (got " + seq + ", expected " + expectedSeq + ")");
        }
        int ctLen = bodyLen - 4 - IV_LEN;
        if (ctLen <= 0 || ctLen % 16 != 0) {
            throw new GeneralSecurityException("bad ciphertext length");
        }
        byte[] iv = new byte[IV_LEN];
        System.arraycopy(body, 4, iv, 0, IV_LEN);
        Cipher cipher = Cipher.getInstance("AES/CBC/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(encKey, "AES"), new IvParameterSpec(iv));
        return pkcs7Unpad(cipher.doFinal(body, 4 + IV_LEN, ctLen));
    }

    /** Wraps an envelope as a wire text frame. */
    public static String frame(byte[] envelope) {
        return PREFIX + b64u(envelope);
    }

    /** Parses a wire text frame back into envelope bytes. */
    public static byte[] unframe(String text) throws GeneralSecurityException {
        if (text == null || !text.startsWith(PREFIX)) {
            throw new GeneralSecurityException("not a " + PREFIX + " frame");
        }
        try {
            return b64uDecode(text.substring(PREFIX.length()));
        } catch (IllegalArgumentException e) {
            throw new GeneralSecurityException("bad base64url frame");
        }
    }
}
