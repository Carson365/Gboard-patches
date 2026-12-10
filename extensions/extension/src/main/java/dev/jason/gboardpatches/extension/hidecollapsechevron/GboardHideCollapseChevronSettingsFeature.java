package dev.jason.gboardpatches.extension.hidecollapsechevron;

import android.content.Context;
import android.util.Log;

import java.util.ArrayList;
import java.util.List;

import dev.jason.gboardpatches.extension.R;
import dev.jason.gboardpatches.extension.settings.GboardPatchesFeatureAvailability;
import dev.jason.gboardpatches.extension.settings.GboardPatchesSettingsContract;
import dev.jason.gboardpatches.extension.settings.GboardSettingsText;

public final class GboardHideCollapseChevronSettingsFeature
        implements GboardPatchesSettingsContract.Feature {
    private static final String TAG = "GboardPatches";

    private final String title;
    private final String summary;
    private final String badge;
    private final String section;
    private final String enabledTitle;
    private final String enabledSummary;
    private final String modeTitle;
    private final String modeSummary;
    private final String modeHideBackLabel;
    private final String modeHideBarLabel;
    private final String modeDialogTitle;

    public GboardHideCollapseChevronSettingsFeature(Context context) {
        title = text(context, R.string.gboard_patches_hide_collapse_chevron_title);
        summary = text(context, R.string.gboard_patches_hide_collapse_chevron_summary);
        badge = text(context, R.string.gboard_patches_header_badge);
        section = text(context, R.string.gboard_patches_hide_collapse_chevron_section);
        enabledTitle = text(context, R.string.gboard_patches_hide_collapse_chevron_enabled_title);
        enabledSummary = text(context, R.string.gboard_patches_hide_collapse_chevron_enabled_summary);
        modeTitle = text(context, R.string.gboard_patches_hide_collapse_chevron_mode_title);
        modeSummary = text(context, R.string.gboard_patches_hide_collapse_chevron_mode_summary);
        modeHideBackLabel = text(context, R.string.gboard_patches_hide_collapse_chevron_mode_hide_back);
        modeHideBarLabel = text(context, R.string.gboard_patches_hide_collapse_chevron_mode_hide_bar);
        modeDialogTitle = text(context, R.string.gboard_patches_hide_collapse_chevron_mode_dialog_title);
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
                context, GboardPatchesFeatureAvailability.FEATURE_HIDE_COLLAPSE_CHEVRON);
    }

    @Override
    public GboardPatchesSettingsContract.Screen buildScreen(
            GboardPatchesSettingsContract.FeatureHost host) {
        try {
            if (host == null || host.getContext() == null) {
                return errorScreen();
            }
            Context context = host.getContext();
            boolean enabled = GboardHideCollapseChevronSettings.readEnabled(context);
            String mode = GboardHideCollapseChevronSettings.readMode(context);
            return buildScreenForState(host, enabled, mode);
        } catch (Throwable failure) {
            Log.w(TAG, "Failed to render hide collapse chevron settings", failure);
            return errorScreen();
        }
    }

    GboardPatchesSettingsContract.Screen buildScreenForState(
            GboardPatchesSettingsContract.FeatureHost host,
            boolean enabled,
            String mode) {
        List<GboardPatchesSettingsContract.Row> rows = new ArrayList<>();
        rows.add(new GboardPatchesSettingsContract.ToggleRow(
                enabledTitle,
                enabledSummary,
                true,
                enabled,
                value -> GboardHideCollapseChevronSettings.writeEnabled(host.getContext(), value)));
        rows.add(new GboardPatchesSettingsContract.SelectorRow(
                modeTitle,
                modeSummary,
                modeLabel(mode),
                enabled,
                () -> showModeDialog(host, mode)));
        return new GboardPatchesSettingsContract.Screen(
                title,
                badge,
                title,
                summary,
                List.of(),
                List.of(new GboardPatchesSettingsContract.Section(section, rows)));
    }

    private void showModeDialog(GboardPatchesSettingsContract.FeatureHost host, String current) {
        String[] labels = new String[] {modeHideBackLabel, modeHideBarLabel};
        String[] values = new String[] {
                GboardHideCollapseChevronSettings.MODE_HIDE_BACK,
                GboardHideCollapseChevronSettings.MODE_HIDE_BAR,
        };
        GboardPatchesSettingsContract.showChoiceDialog(
                host,
                modeDialogTitle,
                labels,
                values,
                GboardHideCollapseChevronSettings.normalizeMode(current),
                null,
                null,
                value -> GboardHideCollapseChevronSettings.writeMode(host.getContext(), value));
    }

    private String modeLabel(String mode) {
        if (GboardHideCollapseChevronSettings.isHideBarMode(mode)) {
            return modeHideBarLabel;
        }
        return modeHideBackLabel;
    }

    private GboardPatchesSettingsContract.Screen errorScreen() {
        return new GboardPatchesSettingsContract.Screen(
                title,
                badge,
                title,
                summary,
                List.of(new GboardPatchesSettingsContract.StatusBlock(
                        title,
                        summary,
                        GboardPatchesSettingsContract.StatusTone.WARNING)),
                List.of());
    }

    private static String text(Context context, int resourceId) {
        return GboardSettingsText.get(context, resourceId);
    }
}
