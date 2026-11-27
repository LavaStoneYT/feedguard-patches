/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.reddit.patches.contentfilter;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Base64;

import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.SecureRandom;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

import app.morphe.extension.shared.Logger;

/**
 * Stores the API keys of the porn trigger filter, encrypted with a key that never leaves
 * the Android Keystore. The values are never logged and are never written to the
 * plain preferences file that the Morphe settings use.
 */
public final class SecureKeyStore {
    private static final String PREFERENCES_NAME = "morphe_porn_filter_keys";
    private static final String KEYSTORE_ALIAS = "morphe_porn_trigger_filter";
    private static final String KEYSTORE_TYPE = "AndroidKeyStore";
    private static final String CIPHER = "AES/GCM/NoPadding";
    private static final int GCM_TAG_BITS = 128;
    private static final int IV_BYTES = 12;

    /**
     * Key names of the stored secrets.
     */
    public static final String GEMINI_API_KEY = "gemini_api_key";
    public static final String CLOUDFLARE_API_TOKEN = "cloudflare_api_token";
    public static final String CLOUDFLARE_ACCOUNT_ID = "cloudflare_account_id";

    private static final Object LOCK = new Object();

    private static SharedPreferences preferences;

    private SecureKeyStore() {
    }

    private static SharedPreferences getPreferences() {
        synchronized (LOCK) {
            if (preferences == null) {
                Context context = app.morphe.extension.shared.Utils.getContext();
                if (context == null) {
                    return null;
                }
                preferences = context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE);
            }
            return preferences;
        }
    }

    /**
     * @return If a value is stored for the key.
     */
    public static boolean isSet(String key) {
        SharedPreferences prefs = getPreferences();
        return prefs != null && !prefs.getString(key, "").isEmpty();
    }

    /**
     * @return The decrypted value, or an empty string if it is not stored or cannot be decrypted.
     */
    public static String get(String key) {
        try {
            SharedPreferences prefs = getPreferences();
            if (prefs == null) return "";

            String stored = prefs.getString(key, "");
            if (stored.isEmpty()) return "";

            byte[] data = Base64.decode(stored, Base64.NO_WRAP);
            byte[] iv = new byte[IV_BYTES];
            System.arraycopy(data, 0, iv, 0, IV_BYTES);

            Cipher cipher = Cipher.getInstance(CIPHER);
            cipher.init(Cipher.DECRYPT_MODE, getKey(), new GCMParameterSpec(GCM_TAG_BITS, iv));
            cipher.updateAAD(key.getBytes(StandardCharsets.UTF_8));
            byte[] plain = cipher.doFinal(data, IV_BYTES, data.length - IV_BYTES);
            return new String(plain, StandardCharsets.UTF_8);
        } catch (Exception ex) {
            // A wrong value or a key that was invalidated. Never log the value itself.
            Logger.printException(() -> "Could not read secure key: " + key, ex);
            return "";
        }
    }

    /**
     * Encrypts and stores the value. Storing an empty value removes the key.
     *
     * @return If the value was stored.
     */
    public static boolean put(String key, String value) {
        try {
            SharedPreferences prefs = getPreferences();
            if (prefs == null) return false;

            if (value == null || value.trim().isEmpty()) {
                prefs.edit().remove(key).commit();
                return true;
            }

            byte[] iv = new byte[IV_BYTES];
            new SecureRandom().nextBytes(iv);

            Cipher cipher = Cipher.getInstance(CIPHER);
            cipher.init(Cipher.ENCRYPT_MODE, getKey());
            cipher.updateAAD(key.getBytes(StandardCharsets.UTF_8));
            byte[] encrypted = cipher.doFinal(value.trim().getBytes(StandardCharsets.UTF_8));

            byte[] data = new byte[IV_BYTES + encrypted.length];
            System.arraycopy(iv, 0, data, 0, IV_BYTES);
            System.arraycopy(encrypted, 0, data, IV_BYTES, encrypted.length);

            prefs.edit().putString(key, Base64.encodeToString(data, Base64.NO_WRAP)).commit();
            return true;
        } catch (Exception ex) {
            Logger.printException(() -> "Could not store secure key: " + key, ex);
            return false;
        }
    }

    /**
     * Removes all stored secrets.
     */
    public static void clear() {
        SharedPreferences prefs = getPreferences();
        if (prefs != null) {
            prefs.edit().clear().commit();
        }
    }

    /**
     * @return The AES key of the Android Keystore, created on first use.
     */
    private static SecretKey getKey() throws Exception {
        KeyStore keyStore = KeyStore.getInstance(KEYSTORE_TYPE);
        keyStore.load(null);

        KeyStore.Entry entry = keyStore.getEntry(KEYSTORE_ALIAS, null);
        if (entry instanceof KeyStore.SecretKeyEntry secretKeyEntry) {
            return secretKeyEntry.getSecretKey();
        }

        KeyGenerator generator = KeyGenerator.getInstance("AES", KEYSTORE_TYPE);
        SecretKey key = generator.generateKey();
        keyStore.setEntry(KEYSTORE_ALIAS, new KeyStore.SecretKeyEntry(key), null);
        return key;
    }
}
