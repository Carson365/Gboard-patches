package dev.jason.gboardpatches.extension.alwaysautocorrect;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.text.InputType;
import android.view.inputmethod.EditorInfo;

import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.util.List;

import dev.jason.gboardpatches.extension.settings.GboardPatchesSettingsContract;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public final class GboardAlwaysAutocorrectTest {
    @After
    public void tearDown() {
        GboardAlwaysAutocorrectRuntime.resetForTests();
    }

    @Test
    public void defaultsFailClosedUntilMasterEnabledAndRestrictSensitiveScenarios() {
        GboardAlwaysAutocorrectSettings.Snapshot defaults =
                GboardAlwaysAutocorrectSettings.Snapshot.defaults();
        assertFalse(defaults.enabled);
        assertTrue(defaults.forceAppOptOut);
        assertTrue(defaults.forceMissingFlag);
        assertTrue(defaults.forceSearchFilter);
        assertTrue(defaults.forceWebEditText);
        assertFalse(defaults.forceUri);
        assertFalse(defaults.forceEmail);
        assertFalse(defaults.forceTypeNull);
        assertFalse(defaults.forceNumericDateTime);
        assertFalse(defaults.forcePassword);

        EditorInfo noSuggest = info(
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS, 0);
        assertFalse(GboardAlwaysAutocorrectPolicy.shouldForceAutocorrect(defaults, noSuggest));
    }

    @Test
    public void granularScenariosHonorPerScenarioFlagsAndKeepPasswordLearningDisabled() {
        GboardAlwaysAutocorrectSettings.Snapshot onlyCommon =
                new GboardAlwaysAutocorrectSettings.Snapshot(
                        true,
                        true,
                        true,
                        true,
                        true,
                        false,
                        false,
                        false,
                        false,
                        false);

        EditorInfo appOptOut = info(
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS, 0);
        EditorInfo missingFlag = info(InputType.TYPE_CLASS_TEXT, 0);
        EditorInfo searchBar = info(
                InputType.TYPE_CLASS_TEXT, EditorInfo.IME_ACTION_SEARCH);
        EditorInfo webField = info(
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_WEB_EDIT_TEXT, 0);
        EditorInfo uriField = info(
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI, 0);
        EditorInfo emailField = info(
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS, 0);
        EditorInfo rawTerminal = info(InputType.TYPE_NULL, 0);
        EditorInfo numericField = info(InputType.TYPE_CLASS_NUMBER, 0);
        EditorInfo passwordField = info(
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD, 0);

        assertTrue(GboardAlwaysAutocorrectPolicy.shouldForceAutocorrect(onlyCommon, appOptOut));
        assertTrue(GboardAlwaysAutocorrectPolicy.shouldForceAutocorrect(onlyCommon, missingFlag));
        assertTrue(GboardAlwaysAutocorrectPolicy.shouldForceAutocorrect(onlyCommon, searchBar));
        assertTrue(GboardAlwaysAutocorrectPolicy.shouldForceAutocorrect(onlyCommon, webField));
        assertFalse(GboardAlwaysAutocorrectPolicy.shouldForceAutocorrect(onlyCommon, uriField));
        assertFalse(GboardAlwaysAutocorrectPolicy.shouldForceAutocorrect(onlyCommon, emailField));
        assertFalse(GboardAlwaysAutocorrectPolicy.shouldForceAutocorrect(onlyCommon, rawTerminal));
        assertFalse(GboardAlwaysAutocorrectPolicy.shouldForceAutocorrect(onlyCommon, numericField));
        assertFalse(GboardAlwaysAutocorrectPolicy.shouldForceAutocorrect(onlyCommon, passwordField));
        assertFalse(GboardAlwaysAutocorrectPolicy.shouldBypassTypeNullGate(onlyCommon, rawTerminal));
        assertFalse(GboardAlwaysAutocorrectPolicy.shouldBypassNumericDateTimeGate(
                onlyCommon, numericField));

        GboardAlwaysAutocorrectSettings.Snapshot allEnabled =
                new GboardAlwaysAutocorrectSettings.Snapshot(
                        true, true, true, true, true, true, true, true, true, true);

        assertTrue(GboardAlwaysAutocorrectPolicy.shouldForceAutocorrect(allEnabled, uriField));
        assertTrue(GboardAlwaysAutocorrectPolicy.shouldForceAutocorrect(allEnabled, emailField));
        assertTrue(GboardAlwaysAutocorrectPolicy.shouldForceAutocorrect(allEnabled, rawTerminal));
        assertTrue(GboardAlwaysAutocorrectPolicy.shouldForceAutocorrect(allEnabled, numericField));
        assertTrue(GboardAlwaysAutocorrectPolicy.shouldForceAutocorrect(allEnabled, passwordField));
        assertTrue(GboardAlwaysAutocorrectPolicy.shouldForceSuggestions(allEnabled, passwordField));
        assertFalse(GboardAlwaysAutocorrectPolicy.shouldForceLearning(allEnabled, passwordField));
        assertTrue(GboardAlwaysAutocorrectPolicy.shouldForceLearning(allEnabled, uriField));
        assertTrue(GboardAlwaysAutocorrectPolicy.shouldBypassTypeNullGate(allEnabled, rawTerminal));
        assertTrue(GboardAlwaysAutocorrectPolicy.shouldBypassNumericDateTimeGate(
                allEnabled, numericField));
    }

    @Test
    public void settingsScreenExposesGeneralStandardAndRestrictedSections() {
        Context context = RuntimeEnvironment.getApplication();
        GboardAlwaysAutocorrectSettingsFeature feature =
                new GboardAlwaysAutocorrectSettingsFeature(context);
        GboardPatchesSettingsContract.Screen screen = feature.buildScreenForState(
                new GboardPatchesSettingsContract.FeatureHost() {
                    @Override
                    public Context getContext() {
                        return context;
                    }

                    @Override
                    public void submit(GboardPatchesSettingsContract.Intent intent) {
                    }
                },
                context,
                GboardAlwaysAutocorrectSettings.Snapshot.defaults());
        List<GboardPatchesSettingsContract.Section> sections = screen.getSections();
        assertEquals(3, sections.size());
        assertEquals(1, sections.get(0).getItems().size());
        assertEquals(4, sections.get(1).getItems().size());
        assertEquals(5, sections.get(2).getItems().size());
    }

    @Test
    public void runtimeGatesForceAllEnabledScenariosIncludingTypeNullPasswordEmailAndSearch() {
        Context context = RuntimeEnvironment.getApplication();
        if (context.getApplicationInfo().metaData == null) {
            context.getApplicationInfo().metaData = new android.os.Bundle();
        }
        context.getApplicationInfo().metaData.putBoolean(
                dev.jason.gboardpatches.extension.settings.GboardPatchesFeatureAvailability.FEATURE_ALWAYS_AUTOCORRECT,
                true);
        GboardAlwaysAutocorrectSettings.writeEnabled(context, true);
        GboardAlwaysAutocorrectSettings.writeFlag(
                context, GboardAlwaysAutocorrectConfig.PREF_KEY_FORCE_URI, true);
        GboardAlwaysAutocorrectSettings.writeFlag(
                context, GboardAlwaysAutocorrectConfig.PREF_KEY_FORCE_EMAIL, true);
        GboardAlwaysAutocorrectSettings.writeFlag(
                context, GboardAlwaysAutocorrectConfig.PREF_KEY_FORCE_TYPE_NULL, true);
        GboardAlwaysAutocorrectSettings.writeFlag(
                context, GboardAlwaysAutocorrectConfig.PREF_KEY_FORCE_NUMERIC_DATETIME, true);
        GboardAlwaysAutocorrectSettings.writeFlag(
                context, GboardAlwaysAutocorrectConfig.PREF_KEY_FORCE_PASSWORD, true);
        GboardAlwaysAutocorrectRuntime.onCreate(context);

        EditorInfo rawNull = info(InputType.TYPE_NULL, 0);
        GboardAlwaysAutocorrectRuntime.beginEval(rawNull);
        assertTrue(GboardAlwaysAutocorrectRuntime.applyBypassTypeNullGate(false));

        EditorInfo nullNoSuggest = info(InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS, 0);
        GboardAlwaysAutocorrectRuntime.beginEval(nullNoSuggest);
        assertTrue(GboardAlwaysAutocorrectRuntime.applyBypassTypeNullGate(false));

        EditorInfo numeric = info(InputType.TYPE_CLASS_NUMBER, 0);
        GboardAlwaysAutocorrectRuntime.beginEval(numeric);
        assertTrue(GboardAlwaysAutocorrectRuntime.applyBypassTypeNullGate(false));
        assertFalse(GboardAlwaysAutocorrectRuntime.applyBypassNumericDateTimeGate(true));

        EditorInfo numPassword = info(InputType.TYPE_CLASS_NUMBER | 0x10, 0);
        GboardAlwaysAutocorrectRuntime.beginEval(numPassword);
        assertTrue(GboardAlwaysAutocorrectRuntime.applyBypassTypeNullGate(false));
        assertFalse(GboardAlwaysAutocorrectRuntime.applyBypassNumericDateTimeGate(true));

        EditorInfo password = info(
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD, 0);
        GboardAlwaysAutocorrectRuntime.beginEval(password);
        assertEquals(0, GboardAlwaysAutocorrectRuntime.filterPasswordVariationGate(0x80));

        EditorInfo email = info(
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS, 0);
        GboardAlwaysAutocorrectRuntime.beginEval(email);
        assertFalse(GboardAlwaysAutocorrectRuntime.applyBypassEmailDecoderGate(true));

        EditorInfo search = info(InputType.TYPE_CLASS_TEXT, EditorInfo.IME_ACTION_SEARCH);
        GboardAlwaysAutocorrectRuntime.beginEval(search);
        assertFalse(GboardAlwaysAutocorrectRuntime.applyBypassSearchDecoderGate(true));
    }

    private static EditorInfo info(int inputType, int imeOptions) {
        EditorInfo editorInfo = new EditorInfo();
        editorInfo.inputType = inputType;
        editorInfo.imeOptions = imeOptions;
        return editorInfo;
    }
}
