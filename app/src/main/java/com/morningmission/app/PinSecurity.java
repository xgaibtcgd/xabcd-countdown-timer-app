package com.morningmission.app;

import android.content.SharedPreferences;

import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

/**
 * The grown-ups PIN.
 *
 * <p>PBKDF2-HMAC-SHA256, a random 16-byte salt, 120,000 iterations, a 256-bit result,
 * and a constant-time comparison. The PIN itself is never stored.
 *
 * <p>Its length is, as {@code pin_len}, so {@link PinPad} can open the moment the last
 * digit is typed instead of waiting for a Continue tap. A PIN saved before that key
 * existed has no length on record; the pad works it out the first time it is entered.
 * The hash and salt, and so every existing PIN, are unchanged.
 */
final class PinSecurity {

    private PinSecurity() {}

    private static final int ITERATIONS = 120_000;
    private static final int KEY_BITS = 256;
    private static final int SALT_BYTES = 16;

    static boolean hasPin(SharedPreferences prefs) {
        return prefs.contains("pin_hash") && prefs.contains("pin_salt");
    }

    static void savePin(SharedPreferences prefs, String pin) {
        try {
            byte[] salt = new byte[SALT_BYTES];
            new SecureRandom().nextBytes(salt);
            byte[] hash = derive(pin, salt);
            prefs.edit()
                 .putString("pin_salt", Base64.getEncoder().encodeToString(salt))
                 .putString("pin_hash", Base64.getEncoder().encodeToString(hash))
                 .putInt("pin_len", pin.length())
                 .apply();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    /** The PIN's length, or 0 when it was saved before the length was recorded. */
    static int pinLength(SharedPreferences prefs) {
        int length = prefs.getInt("pin_len", 0);
        return length >= 4 && length <= 6 ? length : 0;
    }

    /** Records the length of a PIN that has just been verified. */
    static void rememberLength(SharedPreferences prefs, int length) {
        if (pinLength(prefs) != length) prefs.edit().putInt("pin_len", length).apply();
    }

    static boolean verify(SharedPreferences prefs, String pin) {
        try {
            if (!hasPin(prefs)) return false;
            byte[] salt = Base64.getDecoder().decode(prefs.getString("pin_salt", ""));
            byte[] expected = Base64.getDecoder().decode(prefs.getString("pin_hash", ""));
            return MessageDigest.isEqual(expected, derive(pin, salt));
        } catch (Exception e) {
            return false;
        }
    }

    static byte[] derive(String pin, byte[] salt) throws Exception {
        return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                .generateSecret(new PBEKeySpec(pin.toCharArray(), salt, ITERATIONS, KEY_BITS))
                .getEncoded();
    }
}
