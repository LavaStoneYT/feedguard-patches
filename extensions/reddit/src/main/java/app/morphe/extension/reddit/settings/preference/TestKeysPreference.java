/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.reddit.settings.preference;

import static app.morphe.extension.shared.StringRef.str;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.preference.Preference;

import app.morphe.extension.reddit.patches.contentfilter.PornFilterProviders;
import app.morphe.extension.shared.Utils;

/**
 * A button that tests the stored keys of the porn trigger filter with one benign
 * request per provider. No key material is ever shown.
 */
@SuppressWarnings("deprecation")
public final class TestKeysPreference extends Preference {
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    public TestKeysPreference(Context context) {
        super(context);

        setTitle(str("morphe_porn_trigger_filter_test_keys_title"));
        setSummary(str("morphe_porn_trigger_filter_test_keys_summary"));
        setOnPreferenceClickListener(preference -> {
            testKeys();
            return true;
        });
    }

    private void testKeys() {
        Utils.showToastShort(str("morphe_porn_trigger_filter_test_keys_running"));

        Utils.runOnBackgroundThread(() -> {
            String gemini;
            PornFilterProviders.TestResult result = PornFilterProviders.testGeminiKey();
            gemini = result.ok
                    ? str("morphe_porn_trigger_filter_test_keys_ok") + " (p=" + result.p + ")"
                    : str("morphe_porn_trigger_filter_test_keys_failed");

            String cloudflare;
            result = PornFilterProviders.testCloudflareKeys();
            cloudflare = result.ok
                    ? str("morphe_porn_trigger_filter_test_keys_ok") + " (p=" + result.p + ")"
                    : str("morphe_porn_trigger_filter_test_keys_failed");

            final String message = "Gemini: " + gemini + "\nCloudflare: " + cloudflare;
            MAIN.post(() -> Utils.showToastLong(message));
        });
    }
}
