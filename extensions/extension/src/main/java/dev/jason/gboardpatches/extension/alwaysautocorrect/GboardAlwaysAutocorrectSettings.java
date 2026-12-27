package dev.jason.gboardpatches.extension.alwaysautocorrect;

import android.content.Context;
import android.content.SharedPreferences;

import dev.jason.gboardpatches.extension.settings.GboardPatchesSettings;

/**
 * Direct-Boot-safe settings store for Always Autocorrect granular overrides.
 */
public final class GboardAlwaysAutocorrectSettings {
    private GboardAlwaysAutocorrectSettings() {
    }

    public static Snapshot read(Context context) {
        if (context == null) {
            return Snapshot.defaults();
        }
        try {
            return read(GboardPatchesSettings.preferencesOrNull(context));
        } catch (Throwable ignored) {
            return Snapshot.defaults();
        }
    }

    public static Snapshot read(SharedPreferences preferences) {
        if (preferences == null) {
            return Snapshot.defaults();
        }
        return new Snapshot(
                readBool(preferences, GboardAlwaysAutocorrectConfig.PREF_KEY_ENABLED,
                        GboardAlwaysAutocorrectConfig.DEFAULT_ENABLED),
                readBool(preferences, GboardAlwaysAutocorrectConfig.PREF_KEY_FORCE_APP_OPT_OUT,
                        GboardAlwaysAutocorrectConfig.DEFAULT_FORCE_APP_OPT_OUT),
                readBool(preferences, GboardAlwaysAutocorrectConfig.PREF_KEY_FORCE_MISSING_FLAG,
                        GboardAlwaysAutocorrectConfig.DEFAULT_FORCE_MISSING_FLAG),
                readBool(preferences, GboardAlwaysAutocorrectConfig.PREF_KEY_FORCE_SEARCH_FILTER,
                        GboardAlwaysAutocorrectConfig.DEFAULT_FORCE_SEARCH_FILTER),
                readBool(preferences, GboardAlwaysAutocorrectConfig.PREF_KEY_FORCE_WEB_EDIT_TEXT,
                        GboardAlwaysAutocorrectConfig.DEFAULT_FORCE_WEB_EDIT_TEXT),
                readBool(preferences, GboardAlwaysAutocorrectConfig.PREF_KEY_FORCE_URI,
                        GboardAlwaysAutocorrectConfig.DEFAULT_FORCE_URI),
                readBool(preferences, GboardAlwaysAutocorrectConfig.PREF_KEY_FORCE_EMAIL,
                        GboardAlwaysAutocorrectConfig.DEFAULT_FORCE_EMAIL),
                readBool(preferences, GboardAlwaysAutocorrectConfig.PREF_KEY_FORCE_TYPE_NULL,
                        GboardAlwaysAutocorrectConfig.DEFAULT_FORCE_TYPE_NULL),
                readBool(preferences, GboardAlwaysAutocorrectConfig.PREF_KEY_FORCE_NUMERIC_DATETIME,
                        GboardAlwaysAutocorrectConfig.DEFAULT_FORCE_NUMERIC_DATETIME),
                readBool(preferences, GboardAlwaysAutocorrectConfig.PREF_KEY_FORCE_PASSWORD,
                        GboardAlwaysAutocorrectConfig.DEFAULT_FORCE_PASSWORD),
                readBool(preferences, GboardAlwaysAutocorrectConfig.PREF_KEY_FORCE_ENTER_AUTOCORRECT,
                        GboardAlwaysAutocorrectConfig.DEFAULT_FORCE_ENTER_AUTOCORRECT),
                readBool(preferences,
                        GboardAlwaysAutocorrectConfig.PREF_KEY_SUPPRESS_SPELLCHECK_POPUP,
                        GboardAlwaysAutocorrectConfig.DEFAULT_SUPPRESS_SPELLCHECK_POPUP));
    }

    public static boolean writeEnabled(Context context, boolean value) {
        return writeBool(context, GboardAlwaysAutocorrectConfig.PREF_KEY_ENABLED, value);
    }

    public static boolean writeFlag(Context context, String key, boolean value) {
        return writeBool(context, key, value);
    }

    private static boolean readBool(SharedPreferences prefs, String key, boolean defaultValue) {
        if (prefs == null || !prefs.contains(key)) {
            return defaultValue;
        }
        try {
            return prefs.getBoolean(key, defaultValue);
        } catch (ClassCastException ignored) {
            return defaultValue;
        }
    }

    private static boolean writeBool(Context context, String key, boolean value) {
        if (context == null || key == null) {
            return false;
        }
        try {
            SharedPreferences prefs = GboardPatchesSettings.preferencesOrNull(context);
            if (prefs == null) {
                return false;
            }
            return prefs.edit().putBoolean(key, value).commit();
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static final class Snapshot {
        public final boolean enabled;
        public final boolean forceAppOptOut;
        public final boolean forceMissingFlag;
        public final boolean forceSearchFilter;
        public final boolean forceWebEditText;
        public final boolean forceUri;
        public final boolean forceEmail;
        public final boolean forceTypeNull;
        public final boolean forceNumericDateTime;
        public final boolean forcePassword;
        public final boolean forceEnterAutocorrect;
        public final boolean suppressSpellcheckPopup;

        public Snapshot(
                boolean enabled,
                boolean forceAppOptOut,
                boolean forceMissingFlag,
                boolean forceSearchFilter,
                boolean forceWebEditText,
                boolean forceUri,
                boolean forceEmail,
                boolean forceTypeNull,
                boolean forceNumericDateTime,
                boolean forcePassword) {
            this(enabled, forceAppOptOut, forceMissingFlag, forceSearchFilter, forceWebEditText,
                    forceUri, forceEmail, forceTypeNull, forceNumericDateTime, forcePassword,
                    GboardAlwaysAutocorrectConfig.DEFAULT_FORCE_ENTER_AUTOCORRECT,
                    GboardAlwaysAutocorrectConfig.DEFAULT_SUPPRESS_SPELLCHECK_POPUP);
        }

        public Snapshot(
                boolean enabled,
                boolean forceAppOptOut,
                boolean forceMissingFlag,
                boolean forceSearchFilter,
                boolean forceWebEditText,
                boolean forceUri,
                boolean forceEmail,
                boolean forceTypeNull,
                boolean forceNumericDateTime,
                boolean forcePassword,
                boolean forceEnterAutocorrect,
                boolean suppressSpellcheckPopup) {
            this.enabled = enabled;
            this.forceAppOptOut = forceAppOptOut;
            this.forceMissingFlag = forceMissingFlag;
            this.forceSearchFilter = forceSearchFilter;
            this.forceWebEditText = forceWebEditText;
            this.forceUri = forceUri;
            this.forceEmail = forceEmail;
            this.forceTypeNull = forceTypeNull;
            this.forceNumericDateTime = forceNumericDateTime;
            this.forcePassword = forcePassword;
            this.forceEnterAutocorrect = forceEnterAutocorrect;
            this.suppressSpellcheckPopup = suppressSpellcheckPopup;
        }

        public static Snapshot defaults() {
            return new Snapshot(
                    GboardAlwaysAutocorrectConfig.DEFAULT_ENABLED,
                    GboardAlwaysAutocorrectConfig.DEFAULT_FORCE_APP_OPT_OUT,
                    GboardAlwaysAutocorrectConfig.DEFAULT_FORCE_MISSING_FLAG,
                    GboardAlwaysAutocorrectConfig.DEFAULT_FORCE_SEARCH_FILTER,
                    GboardAlwaysAutocorrectConfig.DEFAULT_FORCE_WEB_EDIT_TEXT,
                    GboardAlwaysAutocorrectConfig.DEFAULT_FORCE_URI,
                    GboardAlwaysAutocorrectConfig.DEFAULT_FORCE_EMAIL,
                    GboardAlwaysAutocorrectConfig.DEFAULT_FORCE_TYPE_NULL,
                    GboardAlwaysAutocorrectConfig.DEFAULT_FORCE_NUMERIC_DATETIME,
                    GboardAlwaysAutocorrectConfig.DEFAULT_FORCE_PASSWORD,
                    GboardAlwaysAutocorrectConfig.DEFAULT_FORCE_ENTER_AUTOCORRECT,
                    GboardAlwaysAutocorrectConfig.DEFAULT_SUPPRESS_SPELLCHECK_POPUP);
        }
    }
}
