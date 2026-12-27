package dev.jason.gboardpatches.extension.alwaysautocorrect;

/**
 * Shared preference keys and defaults for granular Always Autocorrect overrides.
 */
public final class GboardAlwaysAutocorrectConfig {
    public static final String PREF_KEY_ENABLED = "pref_always_autocorrect_enabled";
    public static final String PREF_KEY_FORCE_APP_OPT_OUT =
            "pref_always_autocorrect_force_app_opt_out";
    public static final String PREF_KEY_FORCE_MISSING_FLAG =
            "pref_always_autocorrect_force_missing_flag";
    public static final String PREF_KEY_FORCE_SEARCH_FILTER =
            "pref_always_autocorrect_force_search_filter";
    public static final String PREF_KEY_FORCE_WEB_EDIT_TEXT =
            "pref_always_autocorrect_force_web_edit_text";
    public static final String PREF_KEY_FORCE_URI =
            "pref_always_autocorrect_force_uri";
    public static final String PREF_KEY_FORCE_EMAIL =
            "pref_always_autocorrect_force_email";
    public static final String PREF_KEY_FORCE_TYPE_NULL =
            "pref_always_autocorrect_force_type_null";
    public static final String PREF_KEY_FORCE_NUMERIC_DATETIME =
            "pref_always_autocorrect_force_numeric_datetime";
    public static final String PREF_KEY_FORCE_PASSWORD =
            "pref_always_autocorrect_force_password";
    public static final String PREF_KEY_FORCE_ENTER_AUTOCORRECT =
            "pref_always_autocorrect_force_enter_autocorrect";
    public static final String PREF_KEY_SUPPRESS_SPELLCHECK_POPUP =
            "pref_always_autocorrect_suppress_spellcheck_popup";

    public static final boolean DEFAULT_ENABLED = false;
    public static final boolean DEFAULT_FORCE_APP_OPT_OUT = true;
    public static final boolean DEFAULT_FORCE_MISSING_FLAG = true;
    public static final boolean DEFAULT_FORCE_SEARCH_FILTER = true;
    public static final boolean DEFAULT_FORCE_WEB_EDIT_TEXT = true;
    public static final boolean DEFAULT_FORCE_URI = false;
    public static final boolean DEFAULT_FORCE_EMAIL = false;
    public static final boolean DEFAULT_FORCE_TYPE_NULL = false;
    public static final boolean DEFAULT_FORCE_NUMERIC_DATETIME = false;
    public static final boolean DEFAULT_FORCE_PASSWORD = false;
    public static final boolean DEFAULT_FORCE_ENTER_AUTOCORRECT = true;
    public static final boolean DEFAULT_SUPPRESS_SPELLCHECK_POPUP = false;

    private GboardAlwaysAutocorrectConfig() {
    }
}
