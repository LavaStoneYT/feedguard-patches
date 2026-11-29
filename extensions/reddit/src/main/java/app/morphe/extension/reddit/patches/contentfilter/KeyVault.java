/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.reddit.patches.contentfilter;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;

import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * The pure storage logic of the secure key store: AES-GCM with a key of a key source,
 * a fresh random IV for every write that is kept with the ciphertext, the key name as
 * additional authenticated data, and a plaintext fallback for when no key can be
 * obtained from the keystore.
 * <p>
 * This class has no Android dependency, so it is unit tested on the JVM. The Android
 * glue (preferences and the Android Keystore) is in {@link SecureKeyStore}.
 */
public final class KeyVault {
    /**
     * String storage of the secrets, encrypted or plain. Implemented with
     * app-private preferences on Android, with a map in the tests.
     */
    public interface Storage {
        String read(String name);

        void write(String name, String value);

        void delete(String name);
    }

    /**
     * Provides the encryption key. Obtaining the key may fail, which triggers the
     * plaintext fallback. Implemented with the Android Keystore on Android.
     */
    public interface KeySource {
        SecretKey obtainKey() throws Exception;
    }

    /**
     * Result of storing a value.
     */
    public static final class PutResult {
        /**
         * If the value was stored, encrypted or as the plaintext fallback.
         */
        public final boolean stored;

        /**
         * If the value was stored encrypted with AES-GCM.
         */
        public final boolean encrypted;

        /**
         * The failure reason, named after the real cause, or null if nothing failed.
         */
        public final String failure;

        PutResult(boolean stored, boolean encrypted, String failure) {
            this.stored = stored;
            this.encrypted = encrypted;
            this.failure = failure;
        }
    }

    private static final String CIPHER = "AES/GCM/NoPadding";
    private static final int GCM_TAG_BITS = 128;
    private static final int IV_BYTES = 12;
    private static final int MAX_FAILURE_REASON_CHARS = 200;

    /**
     * Marker of the plaintext fallback entry of a secret, appended to the secret name.
     */
    private static final String PLAIN_MARKER = "_plain";

    private final Storage storage;
    private final KeySource keySource;
    private final SecureRandom random = new SecureRandom();

    public KeyVault(Storage storage, KeySource keySource) {
        this.storage = storage;
        this.keySource = keySource;
    }

    /**
     * @param raw The typed value, with pasted leading or trailing whitespace.
     * @return The value without surrounding whitespace, never null-checked here.
     */
    public static String trim(String raw) {
        return raw == null ? "" : raw.trim();
    }

    /**
     * The only validation of a secret: after trimming it must not be empty and must not
     * contain inner whitespace. The format of valid keys changes over time, so prefixes,
     * lengths and characters are never checked.
     *
     * @param trimmed The trimmed value.
     * @return If the value can be stored as a secret.
     */
    public static boolean isValidSecret(String trimmed) {
        if (trimmed == null || trimmed.isEmpty()) {
            return false;
        }
        for (int i = 0; i < trimmed.length(); i++) {
            if (Character.isWhitespace(trimmed.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    /**
     * @return If a value is stored for the secret, encrypted or plain.
     */
    public boolean isSet(String name) {
        return readStored(name) != null || readPlain(name) != null;
    }

    /**
     * @return If the secret is stored with the plaintext fallback because the
     * keystore key could not be obtained.
     */
    public boolean isFallback(String name) {
        return readPlain(name) != null;
    }

    /**
     * @return The decrypted value, or the plain fallback, or an empty string if the
     * secret is not stored or cannot be decrypted.
     */
    public String get(String name) {
        String plain = readPlain(name);
        if (plain != null) {
            return plain;
        }

        String stored = readStored(name);
        if (stored == null) {
            return "";
        }

        try {
            byte[] data = Base64.getDecoder().decode(stored);
            if (data.length <= IV_BYTES) {
                return "";
            }

            byte[] iv = new byte[IV_BYTES];
            System.arraycopy(data, 0, iv, 0, IV_BYTES);

            Cipher cipher = Cipher.getInstance(CIPHER);
            cipher.init(Cipher.DECRYPT_MODE, keySource.obtainKey(), new GCMParameterSpec(GCM_TAG_BITS, iv));
            cipher.updateAAD(name.getBytes(StandardCharsets.UTF_8));
            byte[] plainBytes = cipher.doFinal(data, IV_BYTES, data.length - IV_BYTES);
            return new String(plainBytes, StandardCharsets.UTF_8);
        } catch (Exception ex) {
            // A wrong value or a key that was invalidated. Never log the value itself.
            return "";
        }
    }

    /**
     * Stores the value encrypted with AES-GCM and a fresh random IV that is kept with
     * the ciphertext. Storing never depends on the network or on a passing key test. If
     * the keystore key cannot be obtained, the value falls back to the app-private
     * storage in plain form, and the result names the real cause so the user can be
     * told. Storing an empty value removes the secret.
     *
     * @param name         The name of the secret.
     * @param trimmedValue The trimmed value, checked with {@link #isValidSecret}.
     * @return The result of storing.
     */
    public PutResult put(String name, String trimmedValue) {
        // Pasted whitespace around the value is trimmed here as well, so a pasted key
        // can never be stored with invisible surrounding characters.
        String value = trimmedValue == null ? "" : trimmedValue.trim();

        if (value.isEmpty()) {
            remove(name);
            return new PutResult(true, false, null);
        }

        try {
            byte[] iv = new byte[IV_BYTES];
            random.nextBytes(iv);

            Cipher cipher = Cipher.getInstance(CIPHER);
            // The fresh random IV is passed to the cipher, so the ciphertext is bound to
            // exactly this IV, which is kept with the ciphertext.
            cipher.init(Cipher.ENCRYPT_MODE, keySource.obtainKey(), new GCMParameterSpec(GCM_TAG_BITS, iv));
            cipher.updateAAD(name.getBytes(StandardCharsets.UTF_8));
            byte[] encrypted = cipher.doFinal(value.getBytes(StandardCharsets.UTF_8));

            byte[] data = new byte[IV_BYTES + encrypted.length];
            System.arraycopy(iv, 0, data, 0, IV_BYTES);
            System.arraycopy(encrypted, 0, data, IV_BYTES, encrypted.length);

            storage.write(name, Base64.getEncoder().encodeToString(data));
            storage.delete(plainName(name));
            return new PutResult(true, true, null);
        } catch (Exception keyFailure) {
            // The keystore key could not be obtained or used. The value still must not
            // be lost: it is kept in the app-private storage in plain form.
            try {
                storage.delete(name);
                storage.write(plainName(name), value);
                return new PutResult(true, false, reason(keyFailure));
            } catch (Exception storageFailure) {
                return new PutResult(false, false, reason(storageFailure));
            }
        }
    }

    /**
     * Removes the secret, encrypted and plain.
     */
    public void remove(String name) {
        try {
            storage.delete(name);
            storage.delete(plainName(name));
        } catch (Exception ignored) {
            // Removing a missing secret is not an error.
        }
    }

    /**
     * Removes all secrets.
     */
    public void clearAll() {
        remove(SecureKeyStore.GEMINI_API_KEY);
        remove(SecureKeyStore.CLOUDFLARE_API_TOKEN);
        remove(SecureKeyStore.CLOUDFLARE_ACCOUNT_ID);
    }

    private String readStored(String name) {
        try {
            String value = storage.read(name);
            return value == null || value.isEmpty() ? null : value;
        } catch (Exception ex) {
            return null;
        }
    }

    private String readPlain(String name) {
        try {
            String value = storage.read(plainName(name));
            return value == null || value.isEmpty() ? null : value;
        } catch (Exception ex) {
            return null;
        }
    }

    private String plainName(String name) {
        return name + PLAIN_MARKER;
    }

    private String reason(Exception failure) {
        String type = failure.getClass().getSimpleName();
        String message = failure.getMessage();
        String reason = message == null || message.isBlank() ? type : type + ": " + message;
        return reason.length() > MAX_FAILURE_REASON_CHARS
                ? reason.substring(0, MAX_FAILURE_REASON_CHARS)
                : reason;
    }
}
