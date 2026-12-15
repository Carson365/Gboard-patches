package dev.jason.gboardpatches.extension.clipboard;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import dev.jason.gboardpatches.extension.R;
import dev.jason.gboardpatches.extension.clipboardcontentlimit.GboardClipboardContentLimitSettingsRow;
import dev.jason.gboardpatches.extension.settings.GboardPatchesFeatureAvailability;
import dev.jason.gboardpatches.extension.settings.GboardPatchesSettingsContract;
import dev.jason.gboardpatches.extension.settings.GboardSettingsText;

/**
 * Secondary clipboard settings page holding card layout, metadata badges, retention, and edit-mode options.
 */
public final class GboardClipboardCustomizeFeature implements GboardPatchesSettingsContract.Feature {
    private static final String TAG = "GboardClipboardCustom";
    private static final String EMPTY_PREVIEW_MESSAGE = "";

    private final GboardClipboardLayoutSettingsSection layoutSection =
            new GboardClipboardLayoutSettingsSection();
    private final GboardClipboardMetadataSettingsSection metadataSection =
            new GboardClipboardMetadataSettingsSection();
    private final GboardClipboardRetentionSettingsSection retentionSection =
            new GboardClipboardRetentionSettingsSection();
    private final GboardClipboardContentLimitSettingsRow contentLimitSettingsRow =
            new GboardClipboardContentLimitSettingsRow();

    private String entryTitle = "Card & History Options";
    private String entrySummary =
            "Columns, preview lines, timestamps, retention limits, and edit mode.";

    @Override
    public String getEntryTitle() {
        return entryTitle;
    }

    @Override
    public String getEntrySummary() {
        return entrySummary;
    }

    @Override
    public boolean isAvailable(Context context) {
        initializeText(context);
        return GboardPatchesFeatureAvailability.hasAnyFeature(
                context,
                GboardPatchesFeatureAvailability.FEATURE_CLIPBOARD_ENHANCEMENTS,
                GboardPatchesFeatureAvailability.FEATURE_CLIPBOARD_CONTENT_LIMIT);
    }

    @Override
    public GboardPatchesSettingsContract.Screen buildScreen(
            GboardPatchesSettingsContract.FeatureHost host) {
        try {
            Context context = host.getContext();
            initializeText(context);
            SharedPreferences preferences = GboardClipboardSettings.preferences(context);
            GboardClipboardSettings.ensureDefaults(preferences);

            boolean canQueryAvailability = canQueryFeatureAvailability(context);
            boolean hasClipboardEnhancements = !canQueryAvailability
                    || GboardPatchesFeatureAvailability.hasFeature(
                            context,
                            GboardPatchesFeatureAvailability.FEATURE_CLIPBOARD_ENHANCEMENTS);
            boolean hasClipboardContentLimit = !canQueryAvailability
                    || GboardPatchesFeatureAvailability.hasFeature(
                            context,
                            GboardPatchesFeatureAvailability.FEATURE_CLIPBOARD_CONTENT_LIMIT);
            boolean clipboardEnabled = GboardClipboardSettings.readClipboardEnabled(preferences);

            List<GboardPatchesSettingsContract.Section> sections = new ArrayList<>();
            if (hasClipboardEnhancements) {
                List<GboardPatchesSettingsContract.Row> layoutRows = new ArrayList<>();
                layoutSection.appendRows(layoutRows, host, preferences, clipboardEnabled);
                metadataSection.appendRows(layoutRows, host, preferences, clipboardEnabled);
                sections.add(new GboardPatchesSettingsContract.Section(
                        GboardSettingsText.get(context, R.string.gboard_patches_clipboard_section_layout),
                        layoutRows));

                List<GboardPatchesSettingsContract.Row> retentionRows = new ArrayList<>();
                retentionSection.appendRows(retentionRows, host, preferences, clipboardEnabled);
                retentionRows.add(new GboardPatchesSettingsContract.ToggleRow(
                        GboardSettingsText.get(context,
                                R.string.gboard_patches_clipboard_card_preview_limit_title),
                        GboardSettingsText.get(context,
                                R.string.gboard_patches_clipboard_card_preview_limit_summary),
                        clipboardEnabled,
                        GboardClipboardSettings.readClipboardCardPreviewLimitEnabled(preferences),
                        value -> preferences.edit()
                                .putBoolean(
                                        GboardClipboardSettings
                                                .PREF_KEY_CLIPBOARD_CARD_PREVIEW_LIMIT_ENABLED,
                                        value)
                                .apply()));
                if (hasClipboardContentLimit) {
                    contentLimitSettingsRow.appendRow(retentionRows, host);
                }
                sections.add(new GboardPatchesSettingsContract.Section(
                        GboardSettingsText.get(context, R.string.gboard_patches_clipboard_section_retention),
                        retentionRows));

                List<GboardPatchesSettingsContract.Row> selectionRows = new ArrayList<>();
                appendSelectAllRows(selectionRows, host, context, preferences, clipboardEnabled);
                sections.add(new GboardPatchesSettingsContract.Section("Edit Mode", selectionRows));
            } else if (hasClipboardContentLimit) {
                List<GboardPatchesSettingsContract.Row> retentionRows = new ArrayList<>();
                contentLimitSettingsRow.appendRow(retentionRows, host);
                sections.add(new GboardPatchesSettingsContract.Section(
                        GboardSettingsText.get(context, R.string.gboard_patches_clipboard_section_retention),
                        retentionRows));
            }

            return new GboardPatchesSettingsContract.Screen(
                    entryTitle,
                    GboardSettingsText.get(context, R.string.gboard_patches_clipboard_title),
                    entryTitle,
                    entrySummary,
                    Collections.emptyList(),
                    sections,
                    GboardPatchesSettingsContract.RefreshPolicy.none(),
                    GboardPatchesSettingsContract.PanelStyle.FLAT);
        } catch (Throwable throwable) {
            Log.w(TAG, "Failed to render clipboard customize screen", throwable);
            return new GboardPatchesSettingsContract.Screen(
                    entryTitle,
                    GboardSettingsText.get(host.getContext(), R.string.gboard_patches_clipboard_title),
                    entryTitle,
                    entrySummary,
                    Collections.emptyList(),
                    Collections.emptyList());
        }
    }

    private static void appendSelectAllRows(List<GboardPatchesSettingsContract.Row> rows,
            GboardPatchesSettingsContract.FeatureHost host, Context context,
            SharedPreferences preferences, boolean clipboardEnabled) {
        String title = GboardSettingsText.get(context, R.string.gboard_clipboard_select_all_toggle);
        boolean enabled = GboardClipboardSettings.readSelectAll(preferences);
        rows.add(new GboardPatchesSettingsContract.ToggleRow(
                title,
                GboardSettingsText.get(context, R.string.gboard_clipboard_select_all_summary),
                clipboardEnabled,
                enabled,
                value -> {
                    preferences.edit()
                            .putBoolean(GboardClipboardSettings.PREF_KEY_SELECT_ALL, value)
                            .apply();
                    GboardPatchesSettingsContract.refresh(host);
                },
                new GboardPatchesSettingsContract.PreviewSpec(
                        title, EMPTY_PREVIEW_MESSAGE,
                        GboardPatchesSettingsContract.PreviewLayout.STACKED,
                        new GboardPatchesSettingsContract.PreviewImage(
                                "settings-previews/clipboard/select_all_in_edit_mode.png", ""))));
        if (enabled) {
            rows.add(new GboardPatchesSettingsContract.ToggleRow(
                    GboardSettingsText.get(context, R.string.gboard_clipboard_exclude_pinned),
                    "",
                    clipboardEnabled,
                    GboardClipboardSettings.readExcludePinned(preferences),
                    value -> preferences.edit()
                            .putBoolean(GboardClipboardSettings.PREF_KEY_EXCLUDE_PINNED, value)
                            .apply()));
        }
    }

    private void initializeText(Context context) {
        if (context == null) {
            return;
        }
        entryTitle = GboardSettingsText.get(
                context, R.string.gboard_patches_clipboard_customize_title);
        entrySummary = GboardSettingsText.get(
                context, R.string.gboard_patches_clipboard_customize_summary);
    }

    private static boolean canQueryFeatureAvailability(Context context) {
        if (context == null) {
            return false;
        }
        Context applicationContext = context.getApplicationContext();
        Context lookupContext = applicationContext != null ? applicationContext : context;
        try {
            return lookupContext.getPackageManager() != null
                    && lookupContext.getPackageName() != null;
        } catch (Throwable ignored) {
            return false;
        }
    }
}
