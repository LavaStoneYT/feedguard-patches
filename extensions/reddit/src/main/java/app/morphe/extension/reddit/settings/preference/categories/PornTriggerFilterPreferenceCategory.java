/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.reddit.settings.preference.categories;

import static app.morphe.extension.shared.StringRef.str;

import android.content.Context;
import android.preference.PreferenceScreen;

import app.morphe.extension.reddit.patches.PornTriggerFilterPatch;
import app.morphe.extension.reddit.patches.contentfilter.SecureKeyStore;
import app.morphe.extension.reddit.settings.Settings;
import app.morphe.extension.reddit.settings.preference.BooleanSettingPreference;
import app.morphe.extension.reddit.settings.preference.NumberSettingPreference;
import app.morphe.extension.reddit.settings.preference.SecureKeyPreference;
import app.morphe.extension.reddit.settings.preference.TestKeysPreference;
import app.morphe.extension.shared.Utils;

/**
 * The settings of the porn trigger filter. The screen includes the keys of the
 * providers, which are stored encrypted with a key of the Android Keystore, and
 * discloses that posts and media are sent to Google and Cloudflare.
 */
@SuppressWarnings("deprecation")
public class PornTriggerFilterPreferenceCategory extends ConditionalPreferenceCategory {
    public PornTriggerFilterPreferenceCategory(Context context, PreferenceScreen screen) {
        super(context, screen, "morphe_porn_trigger_filter_screen",
                "morphe_screen_porn_trigger_filter_title", "morphe_porn_trigger_filter_screen_summary");
    }

    @Override
    public boolean getSettingsStatus() {
        return PornTriggerFilterPatch.isPatchIncluded();
    }

    @Override
    public void addPreferences(Context context) {
        if (!PornTriggerFilterPatch.isPatchIncluded()) {
            return;
        }

        addPreference(new BooleanSettingPreference(context, Settings.PORN_TRIGGER_FILTER));
        addPreference(new NumberSettingPreference(context, Settings.PORN_TRIGGER_FILTER_THRESHOLD));
        addPreference(new BooleanSettingPreference(context, Settings.PORN_TRIGGER_FILTER_HIDE_REDDIT_NSFW));

        // Discloses that the filter sends posts and media to Google and Cloudflare.
        android.preference.Preference disclosure = new android.preference.Preference(context);
        disclosure.setTitle(str("morphe_porn_trigger_filter_disclosure_title"));
        disclosure.setSummary(str("morphe_porn_trigger_filter_disclosure_summary"));
        disclosure.setSelectable(false);
        addPreference(disclosure);

        addPreference(new SecureKeyPreference(context, SecureKeyStore.GEMINI_API_KEY, true));
        addPreference(new SecureKeyPreference(context, SecureKeyStore.CLOUDFLARE_API_TOKEN, true));
        addPreference(new SecureKeyPreference(context, SecureKeyStore.CLOUDFLARE_ACCOUNT_ID, false));
        addPreference(new TestKeysPreference(context));

        Utils.setPreferenceTitlesToMultiLine(this);
    }
}
