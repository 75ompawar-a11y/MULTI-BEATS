package com.multibeat.app;

import android.util.Base64;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Low-overhead AES-256-GCM + HMAC-SHA256 engine using ThreadLocal instances
 * to avoid per-packet Cipher/Mac allocation jitter at 200 packets/sec.
 */
public final class CryptoEngine {
    public static final int KEY_BYTES = 32;
    public static final int IV_BYTES = 12;
    public static final int GCM_TAG_BITS = 128;
    public static final int GCM_TAG_BYTES = 16;
    public static final int MAC_BYTES = 16;

    private final SecretKeySpec aesKey;
    private final SecretKeySpec macKey;
    private final SecureRandom rng = new SecureRandom();

    private final ThreadLocal<Cipher> cipherLocal = ThreadLocal.withInitial(() -> {
        try {
            return Cipher.getInstance("AES/GCM/NoPadding");
        } catch (Exception e) {
            throw new IllegalStateException("AES/GCM unavailable", e);
        }
    });

    private final ThreadLocal<Mac> macLocal = ThreadLocal.withInitial(() -> {
        try {
            return Mac.getInstance("HmacSHA256");
        } catch (Exception e) {
            throw new IllegalStateException("HmacSHA256 unavailable", e);
        }
    });

    public CryptoEngine(byte[] keyBytes) {
        if (keyBytes == null || keyBytes.length != KEY_BYTES) {
            throw new IllegalArgumentException("Session key must be 32 bytes");
        }
        byte[] copy = Arrays.copyOf(keyBytes, KEY_BYTES);
        this.aesKey = new SecretKeySpec(copy, "AES");
        this.macKey = new SecretKeySpec(deriveMacKey(copy), "HmacSHA256");
        Arrays.fill(copy, (byte) 0);
    }

    public static byte[] generateSessionKey() {
        byte[] key = new byte[KEY_BYTES];
        new SecureRandom().nextBytes(key);
        return key;
    }

    public static String encodeKey(byte[] key) {
        return Base64.encodeToString(key, Base64.NO_WRAP);
    }

    public static byte[] decodeKey(String encoded) {
        return Base64.decode(encoded, Base64.NO_WRAP);
    }

    private static byte[] deriveMacKey(byte[] master) {
        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            sha.update("MULTI-BEAT-V02-MAC:".getBytes(StandardCharsets.UTF_8));
            return sha.digest(master);
        } catch (Exception e) {
            throw new RuntimeException("SHA-256 unavailable", e);
        }
    }

    /** Encrypts plaintext into [12-byte IV][ciphertext + 16-byte GCM tag]. */
    public byte[] encrypt(byte[] plaintext) throws Exception {
        byte[] iv = new byte[IV_BYTES];
        rng.nextBytes(iv);
        Cipher cipher = cipherLocal.get();
        cipher.init(Cipher.ENCRYPT_MODE, aesKey, new GCMParameterSpec(GCM_TAG_BITS, iv));
        byte[] ciphertext = cipher.doFinal(plaintext);
        ByteBuffer out = ByteBuffer.allocate(IV_BYTES + ciphertext.length);
        out.put(iv);
        out.put(ciphertext);
        return out.array();
    }

    /** Decrypts [12-byte IV][ciphertext + 16-byte GCM tag]. */
    public byte[] decrypt(byte[] packet) throws Exception {
        if (packet == null || packet.length <= IV_BYTES + GCM_TAG_BYTES) {
            throw new SecurityException("Packet too short");
        }
        Cipher cipher = cipherLocal.get();
        GCMParameterSpec spec = new GCMParameterSpec(GCM_TAG_BITS, packet, 0, IV_BYTES);
        cipher.init(Cipher.DECRYPT_MODE, aesKey, spec);
        return cipher.doFinal(packet, IV_BYTES, packet.length - IV_BYTES);
    }

    /** 16-byte truncated HMAC-SHA256 tag for control messages. */
    public byte[] sign(byte[] data) throws Exception {
        Mac mac = macLocal.get();
        mac.init(macKey);
        return Arrays.copyOf(mac.doFinal(data), MAC_BYTES);
    }

    public String signBase64(byte[] data) throws Exception {
        return Base64.encodeToString(sign(data), Base64.NO_WRAP);
    }

    public boolean verify(byte[] data, byte[] signature) {
        if (data == null || signature == null || signature.length != MAC_BYTES) return false;
        try {
            return MessageDigest.isEqual(sign(data), signature);
        } catch (Exception e) {
            return false;
        }
    }

    public boolean verifyBase64(byte[] data, String sigB64) {
        if (sigB64 == null || sigB64.isEmpty()) return false;
        try {
            return verify(data, Base64.decode(sigB64, Base64.NO_WRAP));
        } catch (Exception e) {
            return false;
        }
    }
}
