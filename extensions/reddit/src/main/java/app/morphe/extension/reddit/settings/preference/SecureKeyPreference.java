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
import android.text.InputType;
import android.widget.EditText;

import android.util.Pair;

import app.morphe.extension.reddit.patches.contentfilter.KeyVault;
import app.morphe.extension.reddit.patches.contentfilter.SecureKeyStore;
import app.morphe.extension.shared.Utils;
import app.morphe.extension.shared.settings.preference.ResettableEditTextPreference;
import app.morphe.extension.shared.ui.CustomDialog;

/**
 * A text field for a secret of the porn trigger filter, such as an API key. The value
 * is stored encrypted with a key of the Android Keystore, or with the app-private
 * fallback when the keystore is unavailable, and is never shown in full and never
 * logged.
 * <p>
 * The only validation is the trimmed value being non-empty with no inner whitespace:
 * key formats change over time, so prefixes and lengths are never checked. Saving runs
 * off the main thread, never depends on the network, and on failure the typed value is
 * kept and shown again, so the input is never lost.
 */
@SuppressWarnings("deprecation")
public final class SecureKeyPreference extends ResettableEditTextPreference {
    private final String key;

    public SecureKeyPreference(Context context, String key, boolean masked) {
        super(context);

        this.key = key;

        setTitle(str("morphe_" + key + "_title"));

        if (masked) {
            getEditText().setInputType(InputType.TYPE_CLASS_TEXT
                    | InputType.TYPE_TEXT_VARIATION_PASSWORD
                    | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        } else {
            getEditText().setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        }

        // The preference key of the settings framework is not used to store the secret.
        // The value is read from and written to the secure store of the extension.
        setKey(key + "_entry");
        setEnabled(true);
    }

    @Override
    protected void onSetInitialValue(boolean restorePersistedValue, Object defaultValue) {
        // The summary shows the masked value on every reopen of the screen.
        updateSummary();
    }

    @Override
    protected void onDialogClosed(boolean positiveResult) {
        // Not called, the dialog is fully custom. Kept for the editor of the base class.
        super.onDialogClosed(positiveResult);
    }

    @Override
    protected void onClick() {
        showKeyDialog("");
    }

    /**
     * Opens the entry dialog. The value is prefilled when a previous attempt could not
     * be stored, so the typed input is never lost.
     *
     * @param prefill The value to prefill the field with.
     */
    private void showKeyDialog(String prefill) {
        Context context = getContext();
        EditText editText = CustomDialog.createEditText(context);
        editText.setSingleLine(true);
        editText.setText(prefill);
        editText.setSelection(editText.getText().length());
        editText.setHint(str("morphe_" + key + "_hint"));

        String message = null;
        if (SecureKeyStore.isSet(key)) {
            String stored = SecureKeyStore.get(key);
            if (!stored.isEmpty()) {
                message = str("morphe_porn_trigger_filter_key_set") + " " + mask(stored);
                if (SecureKeyStore.isFallback(key)) {
                    message += "\n" + str("morphe_porn_trigger_filter_key_fallback_notice");
                }
            }
        }

        Pair<Dialog, ?> dialogPair = CustomDialog.create(
                context,
                str("morphe_" + key + "_title"),
                message,
                editText,
                str("morphe_settings_save"),
                () -> saveValue(editText.getText().toString()),
                null,
                null,
                null,
                true
        );

        dialogPair.first.show();
    }

    /**
     * Validates and stores the typed value off the main thread. Storing never depends
     * on the network or on a passing key test. On failure the typed value is kept and
     * the dialog reopens with it, so the input is never lost.
     *
     * @param raw The typed value, with possible pasted surrounding whitespace.
     */
    private void saveValue(String raw) {
        String trimmed = KeyVault.trim(raw);

        if (!trimmed.isEmpty() && !KeyVault.isValidSecret(trimmed)) {
            // The only rejected input: inner whitespace. The error names the real
            // cause and the typed value is kept.
            reopenWithError(trimmed, str("morphe_porn_trigger_filter_key_invalid_whitespace"));
            return;
        }

        // Storing runs off the main thread: preferences and the keystore are I/O.
        Utils.runOnBackgroundThread(() -> {
            SecureKeyStore.PutOutcome outcome = SecureKeyStore.put(key, trimmed);

            Utils.runOnMainThread(() -> {
                if (outcome.stored) {
                    if (trimmed.isEmpty()) {
                        Utils.showToastLong(str("morphe_porn_trigger_filter_key_removed"));
                    } else if (!outcome.encrypted) {
                        // Stored, but only with the app-private fallback: tell the user.
                        Utils.showToastLong(String.format(
                                str("morphe_porn_trigger_filter_key_saved_fallback"),
                                outcome.keystoreFailure == null ? "" : outcome.keystoreFailure));
                    } else {
                        Utils.showToastShort(str("morphe_porn_trigger_filter_key_saved"));
                    }
                    updateSummary();
                } else {
                    // The value could not be stored at all. The typed value is kept
                    // and the dialog reopens with the real cause named.
                    String reason = outcome.keystoreFailure == null
                            ? str("morphe_porn_trigger_filter_key_store_failed")
                            : outcome.keystoreFailure;
                    reopenWithError(trimmed,
                            str("morphe_porn_trigger_filter_key_store_failed") + " " + reason);
                }
            });
        });
    }

    /**
     * Reopens the dialog with the typed value prefilled and the failure reason shown.
     * No typed input is ever lost.
     *
     * @param value The value the user typed.
     * @param reason The real cause of the failure.
     */
    private void reopenWithError(String value, String reason) {
        Context context = getContext();
        EditText editText = CustomDialog.createEditText(context);
        editText.setSingleLine(true);
        editText.setText(value);
        editText.setSelection(editText.getText().length());
        editText.setHint(str("morphe_" + key + "_hint"));

        Pair<Dialog, ?> dialogPair = CustomDialog.create(
                context,
                str("morphe_" + key + "_title"),
                reason,
                editText,
                str("morphe_settings_save"),
                () -> saveValue(editText.getText().toString()),
                null,
                null,
                null,
                true
        );

        dialogPair.first.show();
    }

    private void updateSummary() {
        String stored = SecureKeyStore.isSet(key) ? SecureKeyStore.get(key) : "";
        if (!stored.isEmpty()) {
            String summary = str("morphe_porn_trigger_filter_key_saved") + " " + mask(stored);
            if (SecureKeyStore.isFallback(key)) {
                summary += " " + str("morphe_porn_trigger_filter_key_fallback_summary");
            }
            setSummary(summary);
        } else {
            setSummary(str(key + "_summary"));
        }
    }

    /**
     * Masks a stored secret for the summary, so the saved value is recognizable but
     * never shown in full.
     *
     * @param value The stored secret.
     * @return The masked value.
     */
    static String mask(String value) {
        if (value == null || value.isEmpty()) {
            return "";
        }
        if (value.length() <= 8) {
            return "••••";
        }
        return value.substring(0, Math.min(5, value.length() - 4)) + "••••"
                + value.substring(value.length() - 4);
    }
}
