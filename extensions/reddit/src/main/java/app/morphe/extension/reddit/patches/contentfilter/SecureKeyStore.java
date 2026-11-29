/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.reddit.patches.contentfilter;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;

import java.security.KeyStore;

import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;

import app.morphe.extension.shared.Logger;

/**
 * Stores the API keys of the porn trigger filter, encrypted with an AES key that never
 * leaves the Android Keystore. The values are never logged and are never written to the
 * plain preferences file that the Morphe settings use.
 * <p>
 * The AES key is generated inside the Android Keystore with {@link KeyGenParameterSpec}
 * for GCM with no padding, without StrongBox and without user authentication, so the
 * key works on every device that has a Keystore. If the keystore key cannot be
 * obtained, the value is still stored, as the plaintext fallback of the app-private
 * storage, and the user is told. Storing never depends on the network.
 * <p>
 * The pure logic is in {@link KeyVault}, which is unit tested.
 */
public final class SecureKeyStore {
    private static final String PREFERENCES_NAME = "morphe_porn_filter_keys";
    private static final String KEYSTORE_ALIAS = "morphe_porn_trigger_filter";
    private static final String KEYSTORE_TYPE = "AndroidKeyStore";

    /**
     * Key names of the stored secrets.
     */
    public static final String GEMINI_API_KEY = "gemini_api_key";
    public static final String CLOUDFLARE_API_TOKEN = "cloudflare_api_token";
    public static final String CLOUDFLARE_ACCOUNT_ID = "cloudflare_account_id";

    /**
     * Result of storing a secret, so the settings can name the real cause.
     */
    public static final class PutOutcome {
        /**
         * If the value was stored, encrypted or as the plaintext fallback.
         */
        public final boolean stored;

        /**
         * If the value was stored encrypted with AES-GCM.
         */
        public final boolean encrypted;

        /**
         * The failure reason of the keystore, or null if nothing failed. The caller
         * tells the user when the value is only stored with the fallback.
         */
        public final String keystoreFailure;

        PutOutcome(boolean stored, boolean encrypted, String keystoreFailure) {
            this.stored = stored;
            this.encrypted = encrypted;
            this.keystoreFailure = keystoreFailure;
        }
    }

    private static final Object LOCK = new Object();
    private static KeyVault vault;

    private SecureKeyStore() {
    }

    /**
     * @param name The name of the secret.
     * @return The decrypted value, or an empty string if it is not stored or cannot be
     * decrypted.
     */
    public static String get(String name) {
        KeyVault store = vault();
        return store == null ? "" : store.get(name);
    }

    /**
     * @param name The name of the secret.
     * @return If a value is stored for the secret.
     */
    public static boolean isSet(String name) {
        KeyVault store = vault();
        return store != null && store.isSet(name);
    }

    /**
     * @param name The name of the secret.
     * @return If the secret is only stored with the plaintext fallback, because the
     * keystore key could not be obtained.
     */
    public static boolean isFallback(String name) {
        KeyVault store = vault();
        return store != null && store.isFallback(name);
    }

    /**
     * Stores the trimmed value, encrypted with AES-GCM and a fresh random IV that is
     * kept with the ciphertext. Storing an empty value removes the secret. Storing
     * never depends on the network or on a passing test. Runs preferences and keystore
     * access, so it is called off the main thread by the settings.
     *
     * @param name         The name of the secret.
     * @param trimmedValue The trimmed and validated value.
     * @return The outcome of storing, with the real cause named on failure.
     */
    public static PutOutcome put(String name, String trimmedValue) {
        try {
            KeyVault store = vault();
            if (store == null) {
                return new PutOutcome(false, false, "No app context for the settings storage");
            }

            KeyVault.PutResult result = store.put(name, trimmedValue);
            if (!result.stored) {
                Logger.printException(() -> "Could not store secure key: " + name
                        + " because: " + result.failure);
            }
            return new PutOutcome(result.stored, result.encrypted, result.failure);
        } catch (Exception ex) {
            Logger.printException(() -> "Could not store secure key: " + name, ex);
            return new PutOutcome(false, false, ex.getClass().getSimpleName());
        }
    }

    /**
     * Removes all stored secrets.
     */
    public static void clear() {
        KeyVault store = vault();
        if (store != null) {
            store.clearAll();
        }
    }

    /**
     * @return The vault with the app-private preferences and the Android Keystore key
     * source, or null if the app context is not available yet.
     */
    private static KeyVault vault() {
        synchronized (LOCK) {
            if (vault != null) {
                return vault;
            }

            Context context = app.morphe.extension.shared.Utils.getContext();
            if (context == null) {
                return null;
            }

            SharedPreferences preferences =
                    context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE);
            KeyVault.Storage storage = new PreferencesStorage(preferences);
            KeyVault.KeySource keySource = new KeystoreKeySource();
            vault = new KeyVault(storage, keySource);
            return vault;
        }
    }

    /**
     * The app-private preferences as the string storage of the vault.
     */
    private static final class PreferencesStorage implements KeyVault.Storage {
        private final SharedPreferences preferences;

        PreferencesStorage(SharedPreferences preferences) {
            this.preferences = preferences;
        }

        @Override
        public String read(String name) {
            return preferences.getString(name, null);
        }

        @Override
        public void write(String name, String value) {
            if (!preferences.edit().putString(name, value).commit()) {
                throw new IllegalStateException("The preferences commit was rejected");
            }
        }

        @Override
        public void delete(String name) {
            preferences.edit().remove(name).commit();
        }
    }

    /**
     * The AES-GCM key of the Android Keystore. The key is generated inside the
     * keystore with a {@link KeyGenParameterSpec}, which is what the keystore
     * requires, and stays there: it is never exported and never written out. No
     * StrongBox and no user authentication are requested, so every device with a
     * Keystore can use the key.
     */
    private static final class KeystoreKeySource implements KeyVault.KeySource {
        @Override
        public SecretKey obtainKey() throws Exception {
            KeyStore keyStore = KeyStore.getInstance(KEYSTORE_TYPE);
            keyStore.load(null);

            KeyStore.Entry entry = keyStore.getEntry(KEYSTORE_ALIAS, null);
            if (entry instanceof KeyStore.SecretKeyEntry secretKeyEntry) {
                return secretKeyEntry.getSecretKey();
            }

            // A stale or damaged entry of an earlier version is replaced.
            if (entry != null) {
                keyStore.deleteEntry(KEYSTORE_ALIAS);
            }

            KeyGenerator generator = KeyGenerator.getInstance(
                    KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_TYPE);
            generator.init(new KeyGenParameterSpec.Builder(
                    KEYSTORE_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build());

            // Generated inside the Android Keystore and stored under the alias at once.
            // An imported or caller-provided key, or a keystore without a spec, is
            // exactly what made storing fail on real devices.
            SecretKey key = generator.generateKey();

            entry = keyStore.getEntry(KEYSTORE_ALIAS, null);
            if (entry instanceof KeyStore.SecretKeyEntry secretKeyEntry) {
                return secretKeyEntry.getSecretKey();
            }
            return key;
        }
    }
}
