package dev.jason.gboardpatches.extension.hidecollapsechevron;

import android.content.Context;
import android.content.SharedPreferences;

import dev.jason.gboardpatches.extension.settings.GboardPatchesSettings;

/**
 * Preference keys for hide-collapse-chevron. Default mode is Option A (hide back only).
 */
public final class GboardHideCollapseChevronSettings {
    public static final String PREF_KEY_ENABLED = "pref_hide_collapse_chevron_enabled";
    public static final String PREF_KEY_MODE = "pref_hide_collapse_chevron_mode";

    public static final String MODE_HIDE_BACK = "hide_back";
    public static final String MODE_HIDE_BAR = "hide_bar";

    public static final boolean DEFAULT_ENABLED = true;
    public static final String DEFAULT_MODE = MODE_HIDE_BACK;

    private GboardHideCollapseChevronSettings() {
    }

    public static boolean readEnabled(Context context) {
        return GboardPatchesSettings.readRuntimeSetting(context,
                GboardHideCollapseChevronSettings::readEnabled, DEFAULT_ENABLED);
    }

    public static Boolean readEnabledOrNull(SharedPreferences preferences) {
        if (preferences == null) {
            return null;
        }
        Object raw = preferences.getAll().get(PREF_KEY_ENABLED);
        if (raw == null && !preferences.contains(PREF_KEY_ENABLED)) {
            return DEFAULT_ENABLED;
        }
        if (raw instanceof Boolean value) {
            return value;
        }
        if (raw instanceof String value) {
            if ("true".equalsIgnoreCase(value)) {
                return Boolean.TRUE;
            }
            if ("false".equalsIgnoreCase(value)) {
                return Boolean.FALSE;
            }
        }
        return null;
    }

    public static boolean readEnabled(SharedPreferences preferences) {
        Boolean enabled = readEnabledOrNull(preferences);
        return enabled != null ? enabled.booleanValue() : DEFAULT_ENABLED;
    }

    public static String readMode(Context context) {
        return GboardPatchesSettings.readRuntimeSetting(context,
                GboardHideCollapseChevronSettings::readMode, DEFAULT_MODE);
    }

    public static String readMode(SharedPreferences preferences) {
        if (preferences == null) {
            return DEFAULT_MODE;
        }
        Object raw = preferences.getAll().get(PREF_KEY_MODE);
        if (raw == null && !preferences.contains(PREF_KEY_MODE)) {
            return DEFAULT_MODE;
        }
        if (raw instanceof String value) {
            return normalizeMode(value);
        }
        return DEFAULT_MODE;
    }

    public static String normalizeMode(String mode) {
        if (MODE_HIDE_BAR.equals(mode)) {
            return MODE_HIDE_BAR;
        }
        return MODE_HIDE_BACK;
    }

    public static boolean isHideBarMode(String mode) {
        return MODE_HIDE_BAR.equals(normalizeMode(mode));
    }

    public static void ensureDefaults(SharedPreferences preferences) {
        if (preferences == null) {
            return;
        }
        SharedPreferences.Editor editor = null;
        if (!preferences.contains(PREF_KEY_ENABLED)) {
            editor = preferences.edit();
            editor.putBoolean(PREF_KEY_ENABLED, DEFAULT_ENABLED);
        }
        if (!preferences.contains(PREF_KEY_MODE)) {
            if (editor == null) {
                editor = preferences.edit();
            }
            editor.putString(PREF_KEY_MODE, DEFAULT_MODE);
        }
        if (editor != null) {
            editor.commit();
        }
    }

    public static boolean writeEnabled(Context context, boolean enabled) {
        if (context == null) {
            return false;
        }
        SharedPreferences preferences = GboardPatchesSettings.preferencesOrNull(context);
        if (preferences == null) {
            return false;
        }
        try {
            return preferences.edit().putBoolean(PREF_KEY_ENABLED, enabled).commit();
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    public static boolean writeMode(Context context, String mode) {
        if (context == null) {
            return false;
        }
        SharedPreferences preferences = GboardPatchesSettings.preferencesOrNull(context);
        if (preferences == null) {
            return false;
        }
        try {
            return preferences.edit().putString(PREF_KEY_MODE, normalizeMode(mode)).commit();
        } catch (RuntimeException unavailable) {
            return false;
        }
    }
}
