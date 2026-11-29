/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.reddit.patches.contentfilter;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.HashMap;
import java.util.Map;

import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;

import org.junit.Before;
import org.junit.Test;

/**
 * Unit tests of the pure storage logic of the secure key store: AES-GCM round trips,
 * trimming and validation of every current key format, storing offline, and the
 * plaintext fallback when the keystore key cannot be obtained. Everything runs on the
 * JVM: storing never touches the network.
 */
public class KeyVaultTest {

    /**
     * A legacy Gemini key.
     */
    private static final String LEGACY_GEMINI_KEY = "AIzaSyA1dGZz-9tGqL0vN7fRkq8JW3hYb2c4dEf";

    /**
     * A new style Gemini key, with a dot and a dash.
     */
    private static final String NEW_STYLE_GEMINI_KEY = "AQ.Ab12Cd34Ef56Gh78Ij90Kl12Mn34Op56Qr78St90Uv12Wx34Yz56";

    /**
     * A new style Cloudflare token with the cfut_ prefix and the 8 character checksum,
     * 53 characters in total.
     */
    private static final String NEW_STYLE_CLOUDFLARE_TOKEN = "cfut_Ab12Cd34Ef56Gh78Ij90Kl12Mn34Op56Qr78St90Uv12Wx34";

    /**
     * A Cloudflare token with the cfat_ prefix.
     */
    private static final String OTHER_PREFIX_CLOUDFLARE_TOKEN = "cfat_Ab12Cd34Ef56Gh78Ij90Kl12Mn34Op56Qr78St90Uv12Wx34";

    /**
     * A Cloudflare account ID, 32 hexadecimal characters.
     */
    private static final String CLOUDFLARE_ACCOUNT_ID = "aaaabbbbccccddddeeeeffff11223344";

    private static final String KEY_NAME = "gemini_api_key";

    private final Map<String, String> storageMap = new HashMap<>();

    @Before
    public void setUp() throws Exception {
        storageMap.clear();
    }

    /**
     * @return A vault with a working JDK AES key, as a stand-in for the Android Keystore.
     */
    private KeyVault vault() throws Exception {
        KeyGenerator generator = KeyGenerator.getInstance("AES");
        generator.init(256);
        SecretKey key = generator.generateKey();
        return new KeyVault(new MapStorage(), () -> key);
    }

    /**
     * @return A vault whose key source always fails, as a broken Android Keystore.
     */
    private KeyVault vaultWithBrokenKeystore() {
        return new KeyVault(new MapStorage(), () -> {
            throw new IllegalStateException("AndroidKeyStore key could not be obtained");
        });
    }

    @Test
    public void roundTripReturnsTheStoredValue() throws Exception {
        KeyVault vault = vault();

        KeyVault.PutResult result = vault.put(KEY_NAME, LEGACY_GEMINI_KEY);

        assertTrue(result.stored);
        assertTrue(result.encrypted);
        assertNull(result.failure);
        assertTrue(vault.isSet(KEY_NAME));
        assertFalse(vault.isFallback(KEY_NAME));
        assertEquals(LEGACY_GEMINI_KEY, vault.get(KEY_NAME));
    }

    @Test
    public void everyStoredEntryIsEncryptedWithARandomIV() throws Exception {
        KeyVault vault = vault();
        vault.put(KEY_NAME, LEGACY_GEMINI_KEY);
        String firstEntry = storageMap.get(KEY_NAME);

        // The IV is random, so rewriting the same value changes the entry.
        vault.put(KEY_NAME, LEGACY_GEMINI_KEY);
        String secondEntry = storageMap.get(KEY_NAME);

        assertFalse(firstEntry.equals(secondEntry));
        // The entry is not the plain key.
        assertFalse(firstEntry.contains(LEGACY_GEMINI_KEY));
        assertTrue(firstEntry.length() > LEGACY_GEMINI_KEY.length());
    }

    @Test
    public void everyKeyFormatRoundTrips() throws Exception {
        KeyVault vault = vault();
        String[] formats = {
                LEGACY_GEMINI_KEY,
                NEW_STYLE_GEMINI_KEY,
                NEW_STYLE_CLOUDFLARE_TOKEN,
                OTHER_PREFIX_CLOUDFLARE_TOKEN,
                CLOUDFLARE_ACCOUNT_ID,
        };

        for (String value : formats) {
            assertTrue(KeyVault.isValidSecret(value));

            String name = "secret_" + value.substring(0, 4);
            KeyVault.PutResult result = vault.put(name, value);

            assertTrue(name, result.stored);
            assertTrue(name, result.encrypted);
            assertEquals(name, value, vault.get(name));
        }
    }

    @Test
    public void pastedSurroundingWhitespaceIsTrimmed() throws Exception {
        assertEquals("value", KeyVault.trim("  value  "));
        assertEquals("value", KeyVault.trim("\t\nvalue \r\n"));

        // The store trims again, so pasted whitespace can never break a stored secret.
        KeyVault vault = vault();
        KeyVault.PutResult result = vault.put(KEY_NAME, "  " + LEGACY_GEMINI_KEY + "  ");

        assertTrue(result.stored);
        assertEquals(LEGACY_GEMINI_KEY, vault.get(KEY_NAME));
    }

    @Test
    public void innerWhitespaceIsRejectedAndNothingElseIs() {
        assertFalse(KeyVault.isValidSecret("two words"));
        assertFalse(KeyVault.isValidSecret("AQ.Ab12Cd34Ef56\tGh78Ij90Kl12"));
        assertFalse(KeyVault.isValidSecret(""));
        assertFalse(KeyVault.isValidSecret(null));
        assertFalse(KeyVault.isValidSecret("   "));

        // Every other format detail is accepted: no prefix, length or character checks.
        assertTrue(KeyVault.isValidSecret("a"));
        assertTrue(KeyVault.isValidSecret("anything-at_all.dots"));
        assertTrue(KeyVault.isValidSecret("üñïçödé"));
    }

    @Test
    public void storingAnEmptyValueRemovesTheSecret() throws Exception {
        KeyVault vault = vault();
        vault.put(KEY_NAME, LEGACY_GEMINI_KEY);
        assertTrue(vault.isSet(KEY_NAME));

        KeyVault.PutResult result = vault.put(KEY_NAME, "");

        assertTrue(result.stored);
        assertFalse(vault.isSet(KEY_NAME));
        assertFalse(vault.isFallback(KEY_NAME));
        assertEquals("", vault.get(KEY_NAME));
    }

    @Test
    public void storingWorksOffline() throws Exception {
        // Storing never depends on the network: the vault only uses the local storage
        // and the local key source, so there is nothing that could dial out. This test
        // runs on a JVM without any network configured, and storing still succeeds.
        KeyVault vault = vault();

        KeyVault.PutResult result = vault.put(KEY_NAME, NEW_STYLE_GEMINI_KEY);

        assertTrue(result.stored);
        assertTrue(result.encrypted);
        assertEquals(NEW_STYLE_GEMINI_KEY, vault.get(KEY_NAME));
    }

    @Test
    public void keystoreFailureFallsBackToPlainStorage() {
        KeyVault failingVault = vaultWithBrokenKeystore();

        KeyVault.PutResult result = failingVault.put(KEY_NAME, NEW_STYLE_CLOUDFLARE_TOKEN);

        // The value is still stored, the user can be told, and reading returns it.
        assertTrue(result.stored);
        assertFalse(result.encrypted);
        assertEquals("IllegalStateException: AndroidKeyStore key could not be obtained", result.failure);
        assertTrue(failingVault.isSet(KEY_NAME));
        assertTrue(failingVault.isFallback(KEY_NAME));
        assertEquals(NEW_STYLE_CLOUDFLARE_TOKEN, failingVault.get(KEY_NAME));
    }

    @Test
    public void fallbackEntriesAreClearedWhenEncryptingBecomesPossibleAgain() throws Exception {
        KeyVault failingVault = vaultWithBrokenKeystore();

        failingVault.put(KEY_NAME, NEW_STYLE_CLOUDFLARE_TOKEN);
        assertTrue(failingVault.isFallback(KEY_NAME));
        assertNull(storageMap.get(KEY_NAME));
        assertTrue(storageMap.containsKey(KEY_NAME + "_plain"));

        // When a key source works again, the plain entry is removed and the value is
        // re-stored encrypted.
        KeyVault vault = vault();
        KeyVault.PutResult result = vault.put(KEY_NAME, NEW_STYLE_CLOUDFLARE_TOKEN);

        assertTrue(result.stored);
        assertTrue(result.encrypted);
        assertTrue(storageMap.containsKey(KEY_NAME));
        assertFalse(storageMap.containsKey(KEY_NAME + "_plain"));
    }

    @Test
    public void aFailingKeystoreNeverLosesTheValue() {
        KeyVault failingVault = vaultWithBrokenKeystore();

        KeyVault.PutResult result = failingVault.put(KEY_NAME, CLOUDFLARE_ACCOUNT_ID);

        assertTrue(result.stored);
        assertEquals(CLOUDFLARE_ACCOUNT_ID, failingVault.get(KEY_NAME));
    }

    @Test
    public void aWrongEntryIsNeverReturned() throws Exception {
        // A damaged entry decrypts to nothing instead of returning garbage.
        storageMap.put(KEY_NAME, "not base64 at all!");

        assertEquals("", vault().get(KEY_NAME));
    }

    @Test
    public void anEntryIsBoundToItsKeyName() throws Exception {
        // The key name is additional authenticated data, so an entry cannot be read
        // under another secret's name.
        KeyVault vault = vault();
        vault.put("gemini_api_key", LEGACY_GEMINI_KEY);

        storageMap.put("cloudflare_api_token", storageMap.get("gemini_api_key"));

        assertEquals("", vault.get("cloudflare_api_token"));
        assertEquals(LEGACY_GEMINI_KEY, vault.get("gemini_api_key"));
    }

    /**
     * The in-memory storage of the tests.
     */
    private final class MapStorage implements KeyVault.Storage {
        @Override
        public String read(String name) {
            return storageMap.get(name);
        }

        @Override
        public void write(String name, String value) {
            storageMap.put(name, value);
        }

        @Override
        public void delete(String name) {
            storageMap.remove(name);
        }
    }
}
