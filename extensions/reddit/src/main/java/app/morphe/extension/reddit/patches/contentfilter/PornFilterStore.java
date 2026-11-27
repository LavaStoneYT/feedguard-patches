/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.reddit.patches.contentfilter;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

import app.morphe.extension.shared.Logger;

/**
 * Stores the raw scan results of the porn trigger filter, keyed by item id and
 * the hash of the scanned content, so a threshold change never needs a rescan.
 * <p>
 * The raw P(yes) value of every component is stored per item. The hide decision is
 * made on read, by comparing the stored maximum with the threshold of the settings.
 */
public final class PornFilterStore {
    private static final String PREFERENCES_NAME = "morphe_porn_filter_results";
    private static final String KEY_RESULTS = "results";
    private static final String KEY_REVEALED = "revealed";

    /**
     * Maximum stored items. The oldest are evicted.
     */
    private static final int MAX_ITEMS = 2000;

    private static final Object LOCK = new Object();
    private static SharedPreferences preferences;

    /**
     * Results by item id. The arrays hold the raw P(yes) of each scanned component.
     */
    private static final Map<String, StoredResult> RESULTS = new LinkedHashMap<>() {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, StoredResult> eldest) {
            return size() > MAX_ITEMS;
        }
    };

    /**
     * Ids the user chose to reveal with "View anyway".
     */
    private static final Map<String, Boolean> REVEALED = new LinkedHashMap<>() {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
            return size() > MAX_ITEMS;
        }
    };

    public static final class StoredResult {
        public final String contentHash;
        public final float[] probabilities;

        public StoredResult(String contentHash, float[] probabilities) {
            this.contentHash = contentHash;
            this.probabilities = probabilities;
        }
    }

    private PornFilterStore() {
    }

    private static SharedPreferences getPreferences() {
        synchronized (LOCK) {
            if (preferences == null) {
                Context context = app.morphe.extension.shared.Utils.getContext();
                if (context == null) return null;
                preferences = context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE);
                load();
            }
            return preferences;
        }
    }

    private static void load() {
        try {
            JSONObject json = new JSONObject(preferences.getString(KEY_RESULTS, "{}"));
            Iterator<String> ids = json.keys();
            while (ids.hasNext()) {
                String id = ids.next();
                JSONObject entry = json.getJSONObject(id);
                JSONArray array = entry.getJSONArray("p");
                float[] probabilities = new float[array.length()];
                for (int i = 0; i < array.length(); i++) {
                    probabilities[i] = (float) array.getDouble(i);
                }
                RESULTS.put(id, new StoredResult(entry.getString("h"), probabilities));
            }

            JSONArray revealed = new JSONArray(preferences.getString(KEY_REVEALED, "[]"));
            for (int i = 0; i < revealed.length(); i++) {
                REVEALED.put(revealed.getString(i), Boolean.TRUE);
            }
        } catch (Exception ex) {
            Logger.printException(() -> "PornFilterStore load failure", ex);
        }
    }

    private static void persist() {
        try {
            JSONObject json = new JSONObject();
            for (Map.Entry<String, StoredResult> entry : RESULTS.entrySet()) {
                JSONObject value = new JSONObject();
                value.put("h", entry.getValue().contentHash);
                JSONArray array = new JSONArray();
                for (float p : entry.getValue().probabilities) {
                    array.put(round(p));
                }
                value.put("p", array);
                json.put(entry.getKey(), value);
            }

            preferences.edit()
                    .putString(KEY_RESULTS, json.toString())
                    .putString(KEY_REVEALED, new JSONArray(REVEALED.keySet()).toString())
                    .commit();
        } catch (Exception ex) {
            Logger.printException(() -> "PornFilterStore persist failure", ex);
        }
    }

    private static double round(float p) {
        return Math.round(p * 10000.0) / 10000.0;
    }

    /**
     * @param contentHash Hash of the content the probabilities were computed from.
     * @return The stored result if it matches the content hash, or null.
     */
    public static StoredResult get(String id, String contentHash) {
        getPreferences();
        synchronized (LOCK) {
            StoredResult result = RESULTS.get(id);
            return result != null && result.contentHash.equals(contentHash) ? result : null;
        }
    }

    /**
     * Stores the raw probabilities of an item.
     */
    public static void put(String id, String contentHash, float[] probabilities) {
        SharedPreferences prefs = getPreferences();
        if (prefs == null) return;

        synchronized (LOCK) {
            RESULTS.put(id, new StoredResult(contentHash, probabilities));
            persist();
        }
    }

    /**
     * @return If the user revealed the item with "View anyway".
     */
    public static boolean isRevealed(String id) {
        getPreferences();
        synchronized (LOCK) {
            return REVEALED.containsKey(id);
        }
    }

    /**
     * Marks an item as revealed by the user.
     */
    public static void reveal(String id) {
        SharedPreferences prefs = getPreferences();
        if (prefs == null) return;

        synchronized (LOCK) {
            REVEALED.put(id, Boolean.TRUE);
            persist();
        }
    }

    /**
     * @return The number of stored results.
     */
    public static int size() {
        getPreferences();
        synchronized (LOCK) {
            return RESULTS.size();
        }
    }

    /**
     * Clears all stored results.
     */
    public static void clear() {
        SharedPreferences prefs = getPreferences();
        if (prefs == null) return;

        synchronized (LOCK) {
            RESULTS.clear();
            REVEALED.clear();
            prefs.edit().clear().commit();
        }
    }

    /**
     * Hashes the scanned content, so changed content is scanned again.
     */
    public static String hash(String... parts) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (String part : parts) {
                digest.update((part == null ? "" : part).getBytes(StandardCharsets.UTF_8));
                digest.update((byte) 0);
            }
            byte[] hash = digest.digest();
            StringBuilder builder = new StringBuilder();
            for (int i = 0; i < 8; i++) {
                builder.append(String.format(Locale.ROOT, "%02x", hash[i]));
            }
            return builder.toString();
        } catch (Exception ex) {
            Logger.printException(() -> "hash failure", ex);
            return "unhashed";
        }
    }
}
