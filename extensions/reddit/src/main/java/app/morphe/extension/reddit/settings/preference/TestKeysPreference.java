/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.reddit.settings.preference;

import static app.morphe.extension.shared.StringRef.str;

import android.app.Dialog;
import android.content.Context;
import android.preference.Preference;
import android.util.Pair;

import java.util.Locale;

import app.morphe.extension.reddit.patches.contentfilter.PornFilterProviders;
import app.morphe.extension.shared.Utils;
import app.morphe.extension.shared.ui.CustomDialog;

/**
 * A button that tests the stored keys of the porn trigger filter with one benign
 * request per provider. The test runs off the main thread and is completely separate
 * from storing the keys: a failing test never prevents saving a key.
 * <p>
 * Each provider is reported with the HTTP status and the reason of its answer, such as
 * an unsupported access token type, or with the network error when the request did not
 * reach the provider. Key material is never shown.
 */
@SuppressWarnings("deprecation")
public final class TestKeysPreference extends Preference {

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

        // The key test runs off the main thread, with one tiny real model call per
        // provider, never a token verification endpoint.
        Utils.runOnBackgroundThread(() -> {
            PornFilterProviders.TestResult gemini = PornFilterProviders.testGeminiKey();
            PornFilterProviders.TestResult cloudflare = PornFilterProviders.testCloudflareKeys();

            String message = "Gemini: " + resultLine(gemini)
                    + "\n\nCloudflare: " + resultLine(cloudflare);

            Utils.runOnMainThread(() -> showResult(message));
        });
    }

    /**
     * Shows the results in a dialog, so both providers and their reasons are readable.
     *
     * @param message The per-provider result lines.
     */
    private void showResult(String message) {
        Context context = getContext();

        Pair<Dialog, ?> dialogPair = CustomDialog.create(
                context,
                str("morphe_porn_trigger_filter_test_keys_title"),
                message,
                null,
                str("morphe_settings_close"),
                () -> { },
                null,
                null,
                null,
                true
        );

        dialogPair.first.show();
    }

    /**
     * @param result The result of one provider.
     * @return The result line with the HTTP status and the reason, never with the key.
     */
    private static String resultLine(PornFilterProviders.TestResult result) {
        if (result.ok) {
            String p = Float.isNaN(result.p) ? "n/a" : String.format(Locale.ROOT, "%.2f", result.p);
            return str("morphe_porn_trigger_filter_test_keys_ok") + " (p=" + p + ")";
        }

        String reason = result.reason == null ? "" : ": " + result.reason;
        String status = result.httpStatus > 0 ? "HTTP " + result.httpStatus : "";
        String failed = str("morphe_porn_trigger_filter_test_keys_failed");

        if (!status.isEmpty() && !reason.isEmpty()) {
            return failed + " (" + status + reason + ")";
        }
        if (!status.isEmpty()) {
            return failed + " (" + status + ")";
        }
        return failed + reason;
    }
}
