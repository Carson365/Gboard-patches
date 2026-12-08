package dev.jason.gboardpatches.extension.frostedglass;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import dev.jason.gboardpatches.extension.R;
import dev.jason.gboardpatches.extension.settings.GboardPatchesFeatureAvailability;
import dev.jason.gboardpatches.extension.settings.GboardPatchesSettings;
import dev.jason.gboardpatches.extension.settings.GboardPatchesSettingsContract;
import dev.jason.gboardpatches.extension.settings.GboardSettingsText;

/** Standalone Keyboard Layout settings page for scaling InputView bottom padding (0%-100%). */
public final class GboardBottomBarPaddingSettingsFeature
        implements GboardPatchesSettingsContract.Feature {
    private static final String TAG = "GboardPatchesBlur";
    private final String entryTitle;
    private final String entrySummary;
    private final String headerBadge;
    private final String sectionTitle;
    private final String valueTitle;
    private final String valueSummary;
    private final String customTitle;
    private final String customSummary;
    private final String errorTitle;
    private final String errorSummary;

    public GboardBottomBarPaddingSettingsFeature(Context context) {
        entryTitle = GboardSettingsText.get(context, R.string.gboard_patches_bottom_bar_padding_title);
        entrySummary = GboardSettingsText.get(context, R.string.gboard_patches_bottom_bar_padding_summary);
        headerBadge = GboardSettingsText.get(context, R.string.gboard_patches_header_badge);
        sectionTitle = GboardSettingsText.get(context, R.string.gboard_patches_bottom_bar_padding_section);
        valueTitle = GboardSettingsText.get(context, R.string.gboard_patches_bottom_bar_padding_value_title);
        valueSummary = GboardSettingsText.get(context, R.string.gboard_patches_bottom_bar_padding_value_summary);
        customTitle = GboardSettingsText.get(context, R.string.gboard_patches_bottom_bar_padding_custom_title);
        customSummary = GboardSettingsText.get(context, R.string.gboard_patches_bottom_bar_padding_custom_summary);
        errorTitle = GboardSettingsText.get(context, R.string.gboard_patches_frosted_glass_error_title);
        errorSummary = GboardSettingsText.get(context, R.string.gboard_patches_frosted_glass_error_summary);
    }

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
        return GboardPatchesFeatureAvailability.hasFeature(
                context, GboardPatchesFeatureAvailability.FEATURE_FROSTED_GLASS);
    }

    @Override
    public GboardPatchesSettingsContract.Screen buildScreen(
            GboardPatchesSettingsContract.FeatureHost host) {
        try {
            if (host == null || host.getContext() == null) {
                return errorScreen();
            }
            Context context = host.getContext();
            SharedPreferences preferences = GboardPatchesSettings.preferencesOrNull(context);
            int navPadding = GboardFrostedGlassSettings.readNavPaddingPercent(preferences);
            List<GboardPatchesSettingsContract.Row> rows = Arrays.asList(
                    new GboardPatchesSettingsContract.SliderRow(
                            valueTitle,
                            valueSummary,
                            0,
                            100,
                            5,
                            navPadding,
                            true,
                            percent -> percent + "%",
                            value -> {
                                GboardFrostedGlassSettings.writeNavPaddingPercent(context, value);
                                GboardPatchesSettingsContract.refresh(host);
                            })
                            .setDefaultValue(GboardFrostedGlassSettings.DEFAULT_NAV_PADDING_PERCENT, "Reset")
                            .setRangeLabels("0%", "100%"),
                    new GboardPatchesSettingsContract.SelectorRow(
                            customTitle,
                            customSummary,
                            navPadding + "%",
                            true,
                            () -> GboardPatchesSettingsContract.showTextInputDialog(
                                    host,
                                    customTitle,
                                    "0-100",
                                    Integer.toString(navPadding),
                                    raw -> {
                                        try {
                                            int parsed = Integer.parseInt(raw.trim());
                                            if (parsed < 0 || parsed > 100) {
                                                GboardPatchesSettingsContract.showMessage(
                                                        host, "Enter an integer between 0 and 100.");
                                                return;
                                            }
                                            GboardFrostedGlassSettings.writeNavPaddingPercent(
                                                    context, parsed);
                                            GboardPatchesSettingsContract.refresh(host);
                                        } catch (NumberFormatException invalid) {
                                            GboardPatchesSettingsContract.showMessage(
                                                    host, "Enter an integer between 0 and 100.");
                                        }
                                    })));
            return new GboardPatchesSettingsContract.Screen(
                    entryTitle,
                    headerBadge,
                    entryTitle,
                    "",
                    Collections.emptyList(),
                    Collections.singletonList(new GboardPatchesSettingsContract.Section(sectionTitle, rows)),
                    GboardPatchesSettingsContract.RefreshPolicy.none(),
                    GboardPatchesSettingsContract.PanelStyle.FLAT);
        } catch (Throwable throwable) {
            Log.w(TAG, "Failed to render bottom bar padding settings", throwable);
            return errorScreen();
        }
    }

    private GboardPatchesSettingsContract.Screen errorScreen() {
        return new GboardPatchesSettingsContract.Screen(
                entryTitle,
                headerBadge,
                entryTitle,
                "",
                Collections.singletonList(new GboardPatchesSettingsContract.StatusBlock(
                        errorTitle,
                        errorSummary,
                        GboardPatchesSettingsContract.StatusTone.WARNING)),
                Collections.emptyList());
    }
}
