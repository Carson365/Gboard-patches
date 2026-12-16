package dev.jason.gboardpatches.extension.clipboard;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import dev.jason.gboardpatches.extension.R;
import dev.jason.gboardpatches.extension.clipboardcontentlimit.GboardClipboardContentLimitSettingsRow;
import dev.jason.gboardpatches.extension.settings.GboardPatchesFeatureAvailability;
import dev.jason.gboardpatches.extension.settings.GboardPatchesIcons;
import dev.jason.gboardpatches.extension.settings.GboardPatchesSettingsContract;
import dev.jason.gboardpatches.extension.settings.GboardSettingsText;
import dev.jason.gboardpatches.extension.webclipboard.WebClipboardPreferences;

public final class GboardClipboardSettingsFeature
        implements GboardPatchesSettingsContract.Feature {
    private static final String TAG = "GboardClipboard";
    private static final String EMPTY_PREVIEW_MESSAGE = "";
    private static final String FALLBACK_HEADER_BADGE = "Gboard";
    private static final String FALLBACK_ENTRY_TITLE = "Clipboard";
    private static final String FALLBACK_ENTRY_SUMMARY =
            "Manage clipboard history and cross-device sync.";
    private static final String FALLBACK_ERROR_TITLE = "Clipboard settings unavailable";
    private static final String FALLBACK_ERROR_SUMMARY =
            "The clipboard settings screen failed to load. Reopen Gboard settings and try"
                    + " again.";
    private static final String FALLBACK_SECTION_GENERAL = "General";
    private static final String FALLBACK_SECTION_RETENTION = "Retention";

    private final GboardClipboardContentLimitSettingsRow contentLimitSettingsRow =
            new GboardClipboardContentLimitSettingsRow();
    private final GboardWebClipboardSettingsFeature webClipboardFeature =
            new GboardWebClipboardSettingsFeature();
    private final GboardClipboardCustomizeFeature customizeFeature =
            new GboardClipboardCustomizeFeature();

    private String headerBadge = FALLBACK_HEADER_BADGE;
    private String entryTitle = FALLBACK_ENTRY_TITLE;
    private String entrySummary = FALLBACK_ENTRY_SUMMARY;
    private String errorTitle = FALLBACK_ERROR_TITLE;
    private String errorSummary = FALLBACK_ERROR_SUMMARY;
    private String sectionGeneral = FALLBACK_SECTION_GENERAL;
    private String sectionRetention = FALLBACK_SECTION_RETENTION;

    @Override
    public String getEntryTitle() {
        return entryTitle;
    }

    @Override
    public String getEntrySummary() {
        return entrySummary;
    }

    @Override
    public int getEntryIcon() {
        return GboardPatchesIcons.CLIPBOARD;
    }

    @Override
    public String getEntryTone() {
        return "amber";
    }

    public GboardPatchesSettingsContract.Feature getWebClipboardFeature() {
        return webClipboardFeature;
    }

    public GboardPatchesSettingsContract.Feature getCustomizeFeature() {
        return customizeFeature;
    }

    @Override
    public List<GboardPatchesSettingsContract.Feature> getNavigationChildren() {
        return Arrays.<GboardPatchesSettingsContract.Feature>asList(
                webClipboardFeature, customizeFeature);
    }

    @Override
    public boolean isAvailable(Context context) {
        initializeText(context);
        return GboardPatchesFeatureAvailability.hasAnyFeature(
                context,
                GboardPatchesFeatureAvailability.FEATURE_CLIPBOARD_ENHANCEMENTS,
                GboardPatchesFeatureAvailability.FEATURE_CLIPBOARD_CONTENT_LIMIT,
                GboardPatchesFeatureAvailability.FEATURE_WEB_CLIPBOARD);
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
            boolean hasWebClipboard = !canQueryAvailability
                    || webClipboardFeature.isAvailable(context);
            List<GboardPatchesSettingsContract.Section> sections = new ArrayList<>();

            if (hasClipboardEnhancements) {
                boolean clipboardEnabled = GboardClipboardSettings.readClipboardEnabled(preferences);
                List<GboardPatchesSettingsContract.Row> generalRows = new ArrayList<>();
                generalRows.add(new GboardPatchesSettingsContract.ToggleRow(
                        entryTitle,
                        "",
                        true,
                        clipboardEnabled,
                        value -> preferences.edit()
                                .putBoolean(
                                        GboardClipboardSettings.PREF_KEY_CLIPBOARD_ENABLED,
                                        value)
                                .apply()));
                generalRows.add(new GboardPatchesSettingsContract.ToggleRow(
                        GboardSettingsText.get(
                                context,
                                R.string.gboard_patches_clipboard_show_sensitive_content_title),
                        GboardSettingsText.get(
                                context,
                                R.string.gboard_patches_clipboard_show_sensitive_content_summary),
                        clipboardEnabled,
                        GboardClipboardSettings.readClipboardShowSensitiveContent(preferences),
                        value -> preferences.edit()
                                .putBoolean(
                                        GboardClipboardSettings
                                                .PREF_KEY_CLIPBOARD_SHOW_SENSITIVE_CONTENT,
                                        value)
                                .apply(),
                        buildSensitiveContentPreview(context)));
                customizeFeature.isAvailable(context);
                generalRows.add(new GboardPatchesSettingsContract.NavigationRow(
                        customizeFeature.getEntryTitle(),
                        customizeFeature.getEntrySummary(),
                        clipboardEnabled,
                        () -> GboardPatchesSettingsContract.openFeature(host, customizeFeature)));

                sections.add(new GboardPatchesSettingsContract.Section(sectionGeneral, generalRows));
            } else if (hasClipboardContentLimit) {
                List<GboardPatchesSettingsContract.Row> retentionRows = new ArrayList<>();
                contentLimitSettingsRow.appendRow(retentionRows, host);
                sections.add(new GboardPatchesSettingsContract.Section(
                        sectionRetention, retentionRows));
            }

            if (hasWebClipboard) {
                SharedPreferences webPrefs = WebClipboardPreferences.preferences(context);
                List<GboardPatchesSettingsContract.Row> syncRows = new ArrayList<>();
                syncRows.add(new GboardPatchesSettingsContract.NavigationRow(
                        webClipboardFeature.getEntryTitle(),
                        webClipboardFeature.getHostedEntrySummary(context, webPrefs),
                        true,
                        () -> GboardPatchesSettingsContract.openFeature(host, webClipboardFeature)));
                sections.add(new GboardPatchesSettingsContract.Section("Sync", syncRows));
            }

            if (sections.isEmpty()) {
                return buildErrorScreen();
            }
            return new GboardPatchesSettingsContract.Screen(
                    entryTitle,
                    headerBadge,
                    entryTitle,
                    entrySummary,
                    Collections.emptyList(),
                    sections,
                    GboardPatchesSettingsContract.RefreshPolicy.none(),
                    GboardPatchesSettingsContract.PanelStyle.FLAT);
        } catch (Throwable throwable) {
            Log.w(TAG, "Failed to render clipboard settings screen", throwable);
            return buildErrorScreen();
        }
    }

    private GboardPatchesSettingsContract.Screen buildErrorScreen() {
        List<GboardPatchesSettingsContract.StatusBlock> statusBlocks =
                new ArrayList<GboardPatchesSettingsContract.StatusBlock>();
        statusBlocks.add(new GboardPatchesSettingsContract.StatusBlock(
                errorTitle,
                errorSummary,
                GboardPatchesSettingsContract.StatusTone.WARNING));
        return new GboardPatchesSettingsContract.Screen(
                entryTitle,
                headerBadge,
                entryTitle,
                entrySummary,
                statusBlocks,
                Collections.emptyList());
    }

    private GboardPatchesSettingsContract.PreviewSpec buildSensitiveContentPreview(
            Context context) {
        String title = GboardSettingsText.get(context,
                R.string.gboard_patches_clipboard_show_sensitive_content_title);
        String enabledCaption = GboardSettingsText.get(context,
                R.string.gboard_patches_preview_sensitive_content_enabled_caption);
        String disabledCaption = GboardSettingsText.get(context,
                R.string.gboard_patches_preview_sensitive_content_disabled_caption);
        return new GboardPatchesSettingsContract.PreviewSpec(
                title,
                EMPTY_PREVIEW_MESSAGE,
                GboardPatchesSettingsContract.PreviewLayout.STACKED,
                new GboardPatchesSettingsContract.PreviewImage(
                        "settings-previews/clipboard/show_sensitive_content_enabled.png",
                        enabledCaption),
                new GboardPatchesSettingsContract.PreviewImage(
                        "settings-previews/clipboard/show_sensitive_content_disabled.png",
                        disabledCaption));
    }

    private void initializeText(Context context) {
        headerBadge = GboardSettingsText.get(
                context,
                R.string.gboard_patches_header_badge);
        entryTitle = GboardSettingsText.get(
                context,
                R.string.gboard_patches_clipboard_title);
        entrySummary = GboardSettingsText.get(
                context,
                R.string.gboard_patches_clipboard_summary);
        errorTitle = GboardSettingsText.get(
                context,
                R.string.gboard_patches_clipboard_error_title);
        errorSummary = GboardSettingsText.get(
                context,
                R.string.gboard_patches_clipboard_error_summary);
        sectionGeneral = GboardSettingsText.get(
                context,
                R.string.gboard_patches_clipboard_section_general);
        sectionRetention = GboardSettingsText.get(
                context,
                R.string.gboard_patches_clipboard_section_retention);
    }

    private boolean canQueryFeatureAvailability(Context context) {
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
