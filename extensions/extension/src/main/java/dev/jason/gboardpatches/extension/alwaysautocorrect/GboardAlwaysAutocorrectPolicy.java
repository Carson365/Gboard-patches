package dev.jason.gboardpatches.extension.alwaysautocorrect;

import android.text.InputType;
import android.view.inputmethod.EditorInfo;

/**
 * Pure policy evaluation mapping an {@link EditorInfo} and {@link GboardAlwaysAutocorrectSettings.Snapshot}
 * to per-scenario autocorrect, suggestion-bar, and personalization overrides.
 */
public final class GboardAlwaysAutocorrectPolicy {
    private static final int TYPE_NUMBER_VARIATION_PASSWORD = 0x10;
    private static final int TYPE_TEXT_VARIATION_WEB_EDIT_TEXT = 0xa0;
    private static final int TYPE_TEXT_VARIATION_FILTER = 0xb0;
    private static final int TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS = 0xd0;
    private static final int TYPE_TEXT_VARIATION_WEB_PASSWORD = 0xe0;

    private GboardAlwaysAutocorrectPolicy() {
    }

    public static FieldProfile classify(EditorInfo editorInfo) {
        if (editorInfo == null) {
            return new FieldProfile(false, false, false, false, false, false, false, false, false);
        }
        int inputType = editorInfo.inputType;
        int typeClass = inputType & InputType.TYPE_MASK_CLASS;
        int variation = inputType & InputType.TYPE_MASK_VARIATION;
        int imeAction = editorInfo.imeOptions & EditorInfo.IME_MASK_ACTION;

        boolean isPassword = (typeClass == InputType.TYPE_CLASS_TEXT
                && (variation == InputType.TYPE_TEXT_VARIATION_PASSWORD
                || variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                || variation == TYPE_TEXT_VARIATION_WEB_PASSWORD))
                || (typeClass == InputType.TYPE_CLASS_NUMBER
                && variation == TYPE_NUMBER_VARIATION_PASSWORD);
        boolean isTypeNull = typeClass == InputType.TYPE_NULL;
        boolean isNumericOrDateTime = !isPassword
                && (typeClass == InputType.TYPE_CLASS_NUMBER
                || typeClass == InputType.TYPE_CLASS_PHONE
                || typeClass == InputType.TYPE_CLASS_DATETIME);
        boolean isUri = typeClass == InputType.TYPE_CLASS_TEXT
                && variation == InputType.TYPE_TEXT_VARIATION_URI;
        boolean isEmail = typeClass == InputType.TYPE_CLASS_TEXT
                && (variation == InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
                || variation == TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS);
        boolean isSearchOrFilter = (typeClass == InputType.TYPE_CLASS_TEXT
                && variation == TYPE_TEXT_VARIATION_FILTER)
                || imeAction == EditorInfo.IME_ACTION_SEARCH;
        boolean isWebEditText = typeClass == InputType.TYPE_CLASS_TEXT
                && variation == TYPE_TEXT_VARIATION_WEB_EDIT_TEXT;
        boolean hasNoSuggestionsFlag =
                (inputType & InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS) != 0;
        boolean hasAutoCorrectFlag =
                (inputType & InputType.TYPE_TEXT_FLAG_AUTO_CORRECT) != 0;

        return new FieldProfile(
                isPassword,
                isTypeNull,
                isNumericOrDateTime,
                isUri,
                isEmail,
                isSearchOrFilter,
                isWebEditText,
                hasNoSuggestionsFlag,
                hasAutoCorrectFlag);
    }

    public static boolean shouldForceAutocorrect(
            GboardAlwaysAutocorrectSettings.Snapshot snapshot,
            EditorInfo editorInfo) {
        if (snapshot == null || !snapshot.enabled || editorInfo == null) {
            return false;
        }
        FieldProfile profile = classify(editorInfo);
        if (profile.isPassword) {
            return snapshot.forcePassword;
        }
        if (profile.isTypeNull) {
            return snapshot.forceTypeNull
                    || (profile.hasNoSuggestionsFlag && snapshot.forceAppOptOut);
        }
        if (profile.isNumericOrDateTime) {
            return snapshot.forceNumericDateTime;
        }
        if (profile.isUri) {
            return snapshot.forceUri;
        }
        if (profile.isEmail) {
            return snapshot.forceEmail;
        }
        if (profile.isSearchOrFilter) {
            return snapshot.forceSearchFilter;
        }
        if (profile.isWebEditText) {
            if (!snapshot.forceWebEditText) {
                return false;
            }
            return !profile.hasNoSuggestionsFlag || snapshot.forceAppOptOut;
        }
        if (profile.hasNoSuggestionsFlag) {
            return snapshot.forceAppOptOut;
        }
        if (!profile.hasAutoCorrectFlag) {
            return snapshot.forceMissingFlag;
        }
        // Standard text field with AUTO_CORRECT set that Gboard blocked via app/package exclusion list.
        return snapshot.forceAppOptOut;
    }

    public static boolean shouldForceLearning(
            GboardAlwaysAutocorrectSettings.Snapshot snapshot,
            EditorInfo editorInfo) {
        if (snapshot == null || !snapshot.enabled || editorInfo == null) {
            return false;
        }
        FieldProfile profile = classify(editorInfo);
        // Never persist or personalize words typed into password / PIN fields.
        if (profile.isPassword) {
            return false;
        }
        return shouldForceAutocorrect(snapshot, editorInfo);
    }

    public static boolean shouldForceSuggestions(
            GboardAlwaysAutocorrectSettings.Snapshot snapshot,
            EditorInfo editorInfo) {
        return shouldForceAutocorrect(snapshot, editorInfo);
    }

    public static boolean shouldBypassTypeNullGate(
            GboardAlwaysAutocorrectSettings.Snapshot snapshot,
            EditorInfo editorInfo) {
        return snapshot != null
                && snapshot.enabled
                && snapshot.forceTypeNull
                && classify(editorInfo).isTypeNull;
    }

    public static boolean shouldBypassNumericDateTimeGate(
            GboardAlwaysAutocorrectSettings.Snapshot snapshot,
            EditorInfo editorInfo) {
        return snapshot != null
                && snapshot.enabled
                && snapshot.forceNumericDateTime
                && classify(editorInfo).isNumericOrDateTime;
    }

    public static boolean shouldBypassNonTextClassGate(
            GboardAlwaysAutocorrectSettings.Snapshot snapshot,
            EditorInfo editorInfo) {
        return shouldForceAutocorrect(snapshot, editorInfo);
    }

    public static boolean shouldBypassPasswordGate(
            GboardAlwaysAutocorrectSettings.Snapshot snapshot,
            EditorInfo editorInfo) {
        return snapshot != null
                && snapshot.enabled
                && snapshot.forcePassword
                && classify(editorInfo).isPassword;
    }

    public static boolean shouldBypassEmailDecoderGate(
            GboardAlwaysAutocorrectSettings.Snapshot snapshot,
            EditorInfo editorInfo) {
        return snapshot != null
                && snapshot.enabled
                && snapshot.forceEmail
                && classify(editorInfo).isEmail;
    }

    public static boolean shouldBypassSearchDecoderGate(
            GboardAlwaysAutocorrectSettings.Snapshot snapshot,
            EditorInfo editorInfo) {
        if (!shouldForceAutocorrect(snapshot, editorInfo)) {
            return false;
        }
        FieldProfile profile = classify(editorInfo);
        int imeAction = editorInfo.imeOptions & EditorInfo.IME_MASK_ACTION;
        return profile.isSearchOrFilter
                || profile.isUri
                || imeAction == EditorInfo.IME_ACTION_GO;
    }

    public static boolean shouldForceEnterAutocorrect(
            GboardAlwaysAutocorrectSettings.Snapshot snapshot,
            EditorInfo editorInfo) {
        if (snapshot == null || !snapshot.enabled || !snapshot.forceEnterAutocorrect) {
            return false;
        }
        if (editorInfo == null) {
            return false;
        }
        FieldProfile profile = classify(editorInfo);
        if (profile.isPassword) {
            return snapshot.forcePassword;
        }
        if (profile.isTypeNull) {
            return snapshot.forceTypeNull
                    || (profile.hasNoSuggestionsFlag && snapshot.forceAppOptOut);
        }
        if (profile.isNumericOrDateTime) {
            return snapshot.forceNumericDateTime;
        }
        if (profile.isUri) {
            return snapshot.forceUri;
        }
        if (profile.isEmail) {
            return snapshot.forceEmail;
        }
        if (profile.isWebEditText) {
            return snapshot.forceWebEditText;
        }
        return true;
    }

    public static boolean shouldSuppressSpellcheckPopup(
            GboardAlwaysAutocorrectSettings.Snapshot snapshot) {
        return snapshot != null && snapshot.suppressSpellcheckPopup;
    }

    public static final class FieldProfile {
        public final boolean isPassword;
        public final boolean isTypeNull;
        public final boolean isNumericOrDateTime;
        public final boolean isUri;
        public final boolean isEmail;
        public final boolean isSearchOrFilter;
        public final boolean isWebEditText;
        public final boolean hasNoSuggestionsFlag;
        public final boolean hasAutoCorrectFlag;

        FieldProfile(
                boolean isPassword,
                boolean isTypeNull,
                boolean isNumericOrDateTime,
                boolean isUri,
                boolean isEmail,
                boolean isSearchOrFilter,
                boolean isWebEditText,
                boolean hasNoSuggestionsFlag,
                boolean hasAutoCorrectFlag) {
            this.isPassword = isPassword;
            this.isTypeNull = isTypeNull;
            this.isNumericOrDateTime = isNumericOrDateTime;
            this.isUri = isUri;
            this.isEmail = isEmail;
            this.isSearchOrFilter = isSearchOrFilter;
            this.isWebEditText = isWebEditText;
            this.hasNoSuggestionsFlag = hasNoSuggestionsFlag;
            this.hasAutoCorrectFlag = hasAutoCorrectFlag;
        }
    }
}
