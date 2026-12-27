package dev.jason.gboardpatches.extension.alwaysautocorrect;

import android.content.Context;
import android.util.Log;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import dev.jason.gboardpatches.extension.R;
import dev.jason.gboardpatches.extension.settings.GboardPatchesFeatureAvailability;
import dev.jason.gboardpatches.extension.settings.GboardPatchesSettingsContract;
import dev.jason.gboardpatches.extension.settings.GboardSettingsText;

/**
 * Settings screen exposing master toggle and per-scenario granular controls for Always Autocorrect.
 */
public final class GboardAlwaysAutocorrectSettingsFeature
        implements GboardPatchesSettingsContract.Feature {
    private static final String TAG = "GboardPatches";

    private final String title;
    private final String summary;
    private final String badge;

    public GboardAlwaysAutocorrectSettingsFeature(Context context) {
        this.title = GboardSettingsText.get(
                context, R.string.gboard_patches_always_autocorrect_title);
        this.summary = GboardSettingsText.get(
                context, R.string.gboard_patches_always_autocorrect_summary);
        this.badge = GboardSettingsText.get(context, R.string.gboard_patches_header_badge);
    }

    @Override
    public String getEntryTitle() {
        return title;
    }

    @Override
    public String getEntrySummary() {
        return summary;
    }

    @Override
    public boolean isAvailable(Context context) {
        return GboardPatchesFeatureAvailability.hasFeature(
                context, GboardPatchesFeatureAvailability.FEATURE_ALWAYS_AUTOCORRECT);
    }

    @Override
    public GboardPatchesSettingsContract.Screen buildScreen(
            GboardPatchesSettingsContract.FeatureHost host) {
        try {
            if (host == null || host.getContext() == null) {
                return emptyScreen();
            }
            Context context = host.getContext();
            GboardAlwaysAutocorrectSettings.Snapshot snapshot =
                    GboardAlwaysAutocorrectSettings.read(context);
            return buildScreenForState(host, context, snapshot);
        } catch (Throwable failure) {
            Log.w(TAG, "Failed to render always autocorrect settings", failure);
            return emptyScreen();
        }
    }

    GboardPatchesSettingsContract.Screen buildScreenForState(
            GboardPatchesSettingsContract.FeatureHost host,
            Context context,
            GboardAlwaysAutocorrectSettings.Snapshot snapshot) {
        List<GboardPatchesSettingsContract.Row> generalRows = Arrays.asList(
                new GboardPatchesSettingsContract.ToggleRow(
                        GboardSettingsText.get(context,
                                R.string.gboard_patches_always_autocorrect_enabled_title),
                        GboardSettingsText.get(context,
                                R.string.gboard_patches_always_autocorrect_enabled_summary),
                        true,
                        snapshot.enabled,
                        value -> {
                            GboardAlwaysAutocorrectSettings.writeEnabled(context, value);
                            GboardPatchesSettingsContract.refresh(host);
                        }),
                new GboardPatchesSettingsContract.ToggleRow(
                        GboardSettingsText.get(context,
                                R.string.gboard_patches_always_autocorrect_suppress_spellcheck_popup_title),
                        GboardSettingsText.get(context,
                                R.string.gboard_patches_always_autocorrect_suppress_spellcheck_popup_summary),
                        true,
                        snapshot.suppressSpellcheckPopup,
                        value -> {
                            GboardAlwaysAutocorrectSettings.writeFlag(
                                    context,
                                    GboardAlwaysAutocorrectConfig.PREF_KEY_SUPPRESS_SPELLCHECK_POPUP,
                                    value);
                            GboardPatchesSettingsContract.refresh(host);
                        }));

        List<GboardPatchesSettingsContract.Row> standardRows = Arrays.asList(
                scenarioRow(host, context, snapshot.enabled,
                        R.string.gboard_patches_always_autocorrect_app_opt_out_title,
                        R.string.gboard_patches_always_autocorrect_app_opt_out_summary,
                        GboardAlwaysAutocorrectConfig.PREF_KEY_FORCE_APP_OPT_OUT,
                        snapshot.forceAppOptOut),
                scenarioRow(host, context, snapshot.enabled,
                        R.string.gboard_patches_always_autocorrect_missing_flag_title,
                        R.string.gboard_patches_always_autocorrect_missing_flag_summary,
                        GboardAlwaysAutocorrectConfig.PREF_KEY_FORCE_MISSING_FLAG,
                        snapshot.forceMissingFlag),
                scenarioRow(host, context, snapshot.enabled,
                        R.string.gboard_patches_always_autocorrect_search_filter_title,
                        R.string.gboard_patches_always_autocorrect_search_filter_summary,
                        GboardAlwaysAutocorrectConfig.PREF_KEY_FORCE_SEARCH_FILTER,
                        snapshot.forceSearchFilter),
                scenarioRow(host, context, snapshot.enabled,
                        R.string.gboard_patches_always_autocorrect_web_edit_title,
                        R.string.gboard_patches_always_autocorrect_web_edit_summary,
                        GboardAlwaysAutocorrectConfig.PREF_KEY_FORCE_WEB_EDIT_TEXT,
                        snapshot.forceWebEditText),
                scenarioRow(host, context, snapshot.enabled,
                        R.string.gboard_patches_always_autocorrect_force_enter_title,
                        R.string.gboard_patches_always_autocorrect_force_enter_summary,
                        GboardAlwaysAutocorrectConfig.PREF_KEY_FORCE_ENTER_AUTOCORRECT,
                        snapshot.forceEnterAutocorrect));

        List<GboardPatchesSettingsContract.Row> restrictedRows = Arrays.asList(
                scenarioRow(host, context, snapshot.enabled,
                        R.string.gboard_patches_always_autocorrect_uri_title,
                        R.string.gboard_patches_always_autocorrect_uri_summary,
                        GboardAlwaysAutocorrectConfig.PREF_KEY_FORCE_URI,
                        snapshot.forceUri),
                scenarioRow(host, context, snapshot.enabled,
                        R.string.gboard_patches_always_autocorrect_email_title,
                        R.string.gboard_patches_always_autocorrect_email_summary,
                        GboardAlwaysAutocorrectConfig.PREF_KEY_FORCE_EMAIL,
                        snapshot.forceEmail),
                scenarioRow(host, context, snapshot.enabled,
                        R.string.gboard_patches_always_autocorrect_type_null_title,
                        R.string.gboard_patches_always_autocorrect_type_null_summary,
                        GboardAlwaysAutocorrectConfig.PREF_KEY_FORCE_TYPE_NULL,
                        snapshot.forceTypeNull),
                scenarioRow(host, context, snapshot.enabled,
                        R.string.gboard_patches_always_autocorrect_numeric_title,
                        R.string.gboard_patches_always_autocorrect_numeric_summary,
                        GboardAlwaysAutocorrectConfig.PREF_KEY_FORCE_NUMERIC_DATETIME,
                        snapshot.forceNumericDateTime),
                scenarioRow(host, context, snapshot.enabled,
                        R.string.gboard_patches_always_autocorrect_password_title,
                        R.string.gboard_patches_always_autocorrect_password_summary,
                        GboardAlwaysAutocorrectConfig.PREF_KEY_FORCE_PASSWORD,
                        snapshot.forcePassword));

        return new GboardPatchesSettingsContract.Screen(
                title,
                badge,
                title,
                summary,
                Collections.emptyList(),
                Arrays.asList(
                        new GboardPatchesSettingsContract.Section(
                                GboardSettingsText.get(context,
                                        R.string.gboard_patches_always_autocorrect_section_general),
                                generalRows),
                        new GboardPatchesSettingsContract.Section(
                                GboardSettingsText.get(context,
                                        R.string.gboard_patches_always_autocorrect_section_standard),
                                standardRows),
                        new GboardPatchesSettingsContract.Section(
                                GboardSettingsText.get(context,
                                        R.string.gboard_patches_always_autocorrect_section_restricted),
                                restrictedRows)));
    }

    private static GboardPatchesSettingsContract.ToggleRow scenarioRow(
            GboardPatchesSettingsContract.FeatureHost host,
            Context context,
            boolean masterEnabled,
            int titleResId,
            int summaryResId,
            String prefKey,
            boolean checked) {
        return new GboardPatchesSettingsContract.ToggleRow(
                GboardSettingsText.get(context, titleResId),
                GboardSettingsText.get(context, summaryResId),
                masterEnabled,
                checked,
                value -> {
                    GboardAlwaysAutocorrectSettings.writeFlag(context, prefKey, value);
                    GboardPatchesSettingsContract.refresh(host);
                });
    }

    private GboardPatchesSettingsContract.Screen emptyScreen() {
        return new GboardPatchesSettingsContract.Screen(
                title,
                badge,
                title,
                summary,
                Collections.emptyList(),
                Collections.emptyList());
    }
}
