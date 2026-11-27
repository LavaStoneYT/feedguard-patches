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

import app.morphe.extension.reddit.patches.contentfilter.SecureKeyStore;
import app.morphe.extension.shared.Utils;
import app.morphe.extension.shared.settings.preference.ResettableEditTextPreference;
import app.morphe.extension.shared.ui.CustomDialog;

/**
 * A text field for a secret of the porn trigger filter, such as an API key.
 * The value is stored encrypted with a key of the Android Keystore, and is never
 * shown or logged.
 */
@SuppressWarnings("deprecation")
public final class SecureKeyPreference extends ResettableEditTextPreference {
    private final String key;

    public SecureKeyPreference(Context context, String key, boolean masked) {
        super(context);

        this.key = key;
        setTitle(str("morphe_" + key + "_title"));

        setSummary(str("morphe_" + key + "_summary"));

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
        // Nothing to restore. The summary shows if a value is stored.
        updateSummary();
    }

    @Override
    protected void onDialogClosed(boolean positiveResult) {
        // Not called, the dialog is fully custom. Kept for the editor of the base class.
        super.onDialogClosed(positiveResult);
    }

    @Override
    protected void onClick() {
        showKeyDialog();
    }

    private void showKeyDialog() {
        Context context = getContext();
        EditText editText = CustomDialog.createEditText(context);
        editText.setSingleLine(true);
        editText.setText("");
        editText.setHint(str("morphe_" + key + "_hint"));

        Pair<Dialog, ?> dialogPair = CustomDialog.create(
                context,
                str("morphe_" + key + "_title"),
                SecureKeyStore.isSet(key) ? str("morphe_porn_trigger_filter_key_set") : null,
                editText,
                str("morphe_settings_save"),
                () -> {
                    String value = editText.getText().toString().trim();
                    if (!SecureKeyStore.put(key, value)) {
                        Utils.showToastLong(str("morphe_porn_trigger_filter_key_store_failed"));
                    }
                    updateSummary();
                },
                null,
                null,
                null,
                true
        );

        dialogPair.first.show();
    }

    private void updateSummary() {
        if (SecureKeyStore.isSet(key)) {
            setSummary(str("morphe_porn_trigger_filter_key_set"));
        } else {
            setSummary(str(key + "_summary"));
        }
    }
}
