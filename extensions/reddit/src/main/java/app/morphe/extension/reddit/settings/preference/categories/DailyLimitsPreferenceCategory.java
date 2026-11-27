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

import app.morphe.extension.reddit.patches.DailyQuotaPatch;
import app.morphe.extension.reddit.settings.Settings;
import app.morphe.extension.reddit.settings.preference.NumberSettingPreference;
import app.morphe.extension.shared.Utils;

@SuppressWarnings("deprecation")
public class DailyLimitsPreferenceCategory extends ConditionalPreferenceCategory {
    public DailyLimitsPreferenceCategory(Context context, PreferenceScreen screen) {
        super(context, screen, "morphe_daily_limits_screen",
                "morphe_screen_daily_limits_title", "morphe_daily_limits_screen_summary");
    }

    @Override
    public boolean getSettingsStatus() {
        return DailyQuotaPatch.isPatchIncluded();
    }

    @Override
    public void addPreferences(Context context) {
        if (DailyQuotaPatch.isPatchIncluded()) {
            addPreference(new NumberSettingPreference(context, Settings.DAILY_POST_QUOTA));
            addPreference(new NumberSettingPreference(context, Settings.DAILY_SEARCH_QUOTA));
        }

        Utils.setPreferenceTitlesToMultiLine(this);
    }
}
