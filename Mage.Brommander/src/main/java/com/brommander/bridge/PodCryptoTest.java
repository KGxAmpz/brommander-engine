package com.brommander.bridge;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;

/**
 * Self-test + deterministic cross-language vectors for PodCrypto. The vectors
 * printed here are asserted by godot/tests/test_pod_crypto.gd so the Java
 * bridge and the Godot client are proven to agree byte for byte.
 *
 * Run from bridge/:
 *   mvn -q compile exec:java "-Dexec.mainClass=com.brommander.bridge.PodCryptoTest"
 */
public final class PodCryptoTest {

    private PodCryptoTest() {
    }

    private static byte[] seq(int start, int len) {
        byte[] b = new byte[len];
        for (int i = 0; i < len; i++) {
            b[i] = (byte) (start + i);
        }
        return b;
    }

    private static int failures = 0;

    private static void check(boolean cond, String label) {
        System.out.println((cond ? "  ok   " : "  FAIL ") + label);
        if (!cond) {
            failures++;
        }
    }

    public static void main(String[] args) throws Exception {
        System.out.println("== POD CRYPTO TEST ==");
        byte[] roomKey = seq(0, 32);
        String roomId = "0123456789abcdef";
        byte[] cnonce = seq(0xA0, 16);
        byte[] snonce = seq(0xB0, 16);
        byte[] iv = seq(0x10, 16);
        String plaintext = "{\"type\":\"ping\",\"time\":123}";

        byte[] cp = PodCrypto.clientProof(roomKey, roomId, cnonce);
        byte[] sp = PodCrypto.serverProof(roomKey, roomId, cnonce, snonce);
        PodCrypto.SessionKeys k = PodCrypto.deriveKeys(roomKey, cnonce, snonce);
        byte[] env = PodCrypto.seal(k.c2sEnc, k.c2sMac, 5, iv, plaintext.getBytes(StandardCharsets.UTF_8));

        System.out.println("VECTORS");
        System.out.println("roomKey=" + PodCrypto.b64u(roomKey));
        System.out.println("cnonce=" + PodCrypto.b64u(cnonce));
        System.out.println("snonce=" + PodCrypto.b64u(snonce));
        System.out.println("iv=" + PodCrypto.b64u(iv));
        System.out.println("clientProof=" + PodCrypto.b64u(cp));
        System.out.println("serverProof=" + PodCrypto.b64u(sp));
        System.out.println("c2sEnc=" + PodCrypto.b64u(k.c2sEnc));
        System.out.println("c2sMac=" + PodCrypto.b64u(k.c2sMac));
        System.out.println("s2cEnc=" + PodCrypto.b64u(k.s2cEnc));
        System.out.println("s2cMac=" + PodCrypto.b64u(k.s2cMac));
        System.out.println("frame=" + PodCrypto.frame(env));
        System.out.println("END VECTORS");

        byte[] opened = PodCrypto.open(k.c2sEnc, k.c2sMac, 5, PodCrypto.unframe(PodCrypto.frame(env)));
        check(plaintext.equals(new String(opened, StandardCharsets.UTF_8)), "seal/open round-trips");
        boolean macRejected = false;
        try {
            byte[] bad = env.clone();
            bad[10] ^= 0x01;
            PodCrypto.open(k.c2sEnc, k.c2sMac, 5, bad);
        } catch (GeneralSecurityException e) {
            macRejected = true;
        }
        check(macRejected, "tampered ciphertext is rejected");
        boolean seqRejected = false;
        try {
            PodCrypto.open(k.c2sEnc, k.c2sMac, 6, env);
        } catch (GeneralSecurityException e) {
            seqRejected = true;
        }
        check(seqRejected, "wrong sequence number is rejected");
        boolean wrongKeyRejected = false;
        try {
            PodCrypto.open(k.s2cEnc, k.s2cMac, 5, env);
        } catch (GeneralSecurityException e) {
            wrongKeyRejected = true;
        }
        check(wrongKeyRejected, "wrong direction key is rejected");
        PodCrypto.SessionKeys k2 = PodCrypto.deriveKeys(roomKey, cnonce, snonce);
        check(java.util.Arrays.equals(k.s2cEnc, k2.s2cEnc), "key derivation is deterministic");
        byte[] r = PodCrypto.seal(k.s2cEnc, k.s2cMac, 0, "hello".getBytes(StandardCharsets.UTF_8));
        byte[] r2 = PodCrypto.seal(k.s2cEnc, k.s2cMac, 0, "hello".getBytes(StandardCharsets.UTF_8));
        check(!java.util.Arrays.equals(r, r2), "random IV differs between seals");
        check("hello".equals(new String(PodCrypto.open(k.s2cEnc, k.s2cMac, 0, r), StandardCharsets.UTF_8)), "s2c round-trip");
        System.out.println("== RESULT: " + (failures == 0 ? "PASS" : failures + " FAILED") + " ==");
        System.exit(failures == 0 ? 0 : 1);
    }
}
