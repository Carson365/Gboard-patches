package dev.jason.gboardpatches.extension.clipboard;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;
import android.content.res.Resources;

import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import dev.jason.gboardpatches.extension.settings.GboardPatchesSettingsContract;
import dev.jason.gboardpatches.extension.webclipboard.WebClipboardPreferences;

public final class GboardClipboardSettingsFeatureTest {
    @Test
    public void clipboardRootScreenUsesDeclutteredSectionLayout() {
        InMemorySharedPreferences preferences = new InMemorySharedPreferences();
        GboardClipboardSettings.ensureDefaults(preferences);
        WebClipboardPreferences.ensureDefaults(preferences);
        CapturingHost host = new CapturingHost(preferences);

        GboardClipboardSettingsFeature rootFeature = new GboardClipboardSettingsFeature();
        GboardPatchesSettingsContract.Screen screen = rootFeature.buildScreen(host);

        List<GboardPatchesSettingsContract.Section> sections = screen.getSections();
        Assert.assertEquals(Arrays.asList("General", "Sync"), sectionTitles(sections));
        Assert.assertEquals(3, sections.get(0).getItems().size());
        Assert.assertEquals("ToggleRow", sections.get(0).getItems().get(0).getClass().getSimpleName());
        Assert.assertEquals("", ((GboardPatchesSettingsContract.ToggleRow) sections.get(0).getItems().get(0)).getSummary());
        Assert.assertEquals(
                "NavigationRow",
                sections.get(1).getItems().get(0).getClass().getSimpleName());

        GboardPatchesSettingsContract.ToggleRow sensitiveRow =
                (GboardPatchesSettingsContract.ToggleRow) findRow(
                        screen,
                        "Show sensitive clipboard contents");
        Assert.assertFalse(sensitiveRow.isChecked());
        Assert.assertNotNull(sensitiveRow.getPreviewSpec());
        Assert.assertEquals(
                GboardPatchesSettingsContract.PreviewLayout.STACKED,
                sensitiveRow.getPreviewSpec().getLayout());
        Assert.assertEquals(2, sensitiveRow.getPreviewSpec().getMediaItems().size());
        Assert.assertEquals(
                "settings-previews/clipboard/show_sensitive_content_enabled.png",
                ((GboardPatchesSettingsContract.PreviewImage)
                        sensitiveRow.getPreviewSpec().getMediaItems().get(0)).getAssetPath());
        Assert.assertEquals(
                "settings-previews/clipboard/show_sensitive_content_disabled.png",
                ((GboardPatchesSettingsContract.PreviewImage)
                        sensitiveRow.getPreviewSpec().getMediaItems().get(1)).getAssetPath());
        Assert.assertTrue(preferences.contains(
                GboardClipboardSettings.PREF_KEY_CLIPBOARD_SHOW_SENSITIVE_CONTENT));
        sensitiveRow.getToggleAction().accept(true);
        Assert.assertTrue(GboardClipboardSettings.readClipboardShowSensitiveContent(preferences));

        GboardPatchesSettingsContract.NavigationRow customizeNav =
                (GboardPatchesSettingsContract.NavigationRow) sections.get(0).getItems().get(2);
        Assert.assertEquals("Card & History Options", customizeNav.getTitle().toString());
        customizeNav.getAction().run();
        Assert.assertSame(rootFeature.getCustomizeFeature(), host.openedFeature);

        GboardPatchesSettingsContract.Screen custom =
                rootFeature.getCustomizeFeature().buildScreen(host);
        Assert.assertEquals(
                Arrays.asList("Layout", "Retention", "Edit Mode"),
                sectionTitles(custom.getSections()));
        GboardPatchesSettingsContract.ToggleRow selectAll =
                (GboardPatchesSettingsContract.ToggleRow) findRow(
                        custom, "Add a Select All button in edit mode");
        Assert.assertFalse(selectAll.isChecked());
        Assert.assertEquals("settings-previews/clipboard/select_all_in_edit_mode.png",
                ((GboardPatchesSettingsContract.PreviewImage)
                        selectAll.getPreviewSpec().getMediaItems().get(0)).getAssetPath());
        selectAll.getToggleAction().accept(true);
        GboardPatchesSettingsContract.Screen customEnabled =
                rootFeature.getCustomizeFeature().buildScreen(host);
        GboardPatchesSettingsContract.ToggleRow excludePinned =
                (GboardPatchesSettingsContract.ToggleRow) customEnabled.getSections().get(2)
                        .getItems().get(1);
        Assert.assertEquals("Exclude pinned clips", excludePinned.getTitle());
        excludePinned.getToggleAction().accept(true);
        Assert.assertTrue(GboardClipboardSettings.readExcludePinned(preferences));
        selectAll.getToggleAction().accept(false);
        Assert.assertEquals(1,
                rootFeature.getCustomizeFeature().buildScreen(host).getSections().get(2)
                        .getItems().size());
        Assert.assertEquals(
                "ToggleRow",
                findRow(custom, "Show only the first 1,000 characters")
                        .getClass().getSimpleName());
        Assert.assertEquals(
                "SelectorRow",
                findRow(custom, "Clipboard columns").getClass().getSimpleName());
        Assert.assertEquals(
                "SelectorRow",
                findRow(custom, "Clipboard Custom Character Limit")
                        .getClass().getSimpleName());
    }

    @Test
    public void syncChipReadsStateFromWebClipboardPreferencesFileAndIncludesKfpWhenPaired() {
        InMemorySharedPreferences clipboardPrefs = new InMemorySharedPreferences();
        InMemorySharedPreferences webPrefs = new InMemorySharedPreferences();
        GboardClipboardSettings.ensureDefaults(clipboardPrefs);
        WebClipboardPreferences.ensureDefaults(webPrefs);
        String key = dev.jason.gboardpatches.extension.webclipboard.U32ClipCrypto.generateRoomKey();
        WebClipboardPreferences.setHubToken(webPrefs, "clip_sep");
        WebClipboardPreferences.setHubE2eeKey(webPrefs, key);
        WebClipboardPreferences.setHubEnabled(webPrefs, true);

        Map<String, InMemorySharedPreferences> byFile = new HashMap<>();
        byFile.put(GboardClipboardSettings.PREF_FILE, clipboardPrefs);
        byFile.put(WebClipboardPreferences.PREF_FILE, webPrefs);
        CapturingHost host = new CapturingHost(clipboardPrefs, byFile);

        GboardPatchesSettingsContract.Screen rootScreen =
                new GboardClipboardSettingsFeature().buildScreen(host);
        List<GboardPatchesSettingsContract.Section> sections = rootScreen.getSections();
        Assert.assertEquals("Sync", sections.get(1).getTitle());
        GboardPatchesSettingsContract.NavigationRow syncRow =
                (GboardPatchesSettingsContract.NavigationRow) sections.get(1).getItems().get(0);
        Assert.assertEquals("Ready", syncRow.getSummary());

        GboardPatchesSettingsContract.Screen connScreen =
                GboardClipboardSyncSettingsSection.forTests().buildConnectionScreen(host, webPrefs);
        GboardPatchesSettingsContract.CommandRow reconnectRow =
                (GboardPatchesSettingsContract.CommandRow) findRow(connScreen, "Connect Server");
        reconnectRow.getAction().run();
        Assert.assertTrue(host.openedUrl.contains("&kfp="
                + WebClipboardPreferences.getHubE2eeKeyFingerprint(webPrefs)));
    }

    @Test
    public void clipboardSyncUsesCleanConnectServerFlow() {
        InMemorySharedPreferences preferences = new InMemorySharedPreferences();
        WebClipboardPreferences.ensureDefaults(preferences);
        CapturingHost host = new CapturingHost(preferences);

        GboardPatchesSettingsContract.Screen syncScreen =
                new GboardClipboardSettingsFeature()
                        .getWebClipboardFeature()
                        .buildScreen(host);

        Assert.assertEquals(1, syncScreen.getSections().size());
        Assert.assertEquals(0, syncScreen.getStatusBlocks().size());
        GboardPatchesSettingsContract.ToggleRow primaryRow =
                (GboardPatchesSettingsContract.ToggleRow) findRow(syncScreen, "Clipboard Sync");
        Assert.assertFalse(primaryRow.isChecked());
        Assert.assertEquals("Off", primaryRow.getSummary());
        GboardPatchesSettingsContract.CommandRow connectRow =
                (GboardPatchesSettingsContract.CommandRow) findRow(syncScreen, "Connect Server");
        connectRow.getAction().run();
        Assert.assertNotNull(host.openedUrl);
        Assert.assertTrue(host.openedUrl.startsWith("https://u32.top/clip?pair=gboard"));
        Assert.assertTrue(host.openedUrl.contains("&state="));
        Assert.assertEquals(
                "NavigationRow",
                findRow(syncScreen, "Connection & Security").getClass().getSimpleName());

        String key = dev.jason.gboardpatches.extension.webclipboard.U32ClipCrypto.generateRoomKey();
        WebClipboardPreferences.setHubToken(preferences, "clip_testtok");
        WebClipboardPreferences.setHubE2eeKey(preferences, key);
        WebClipboardPreferences.setHubEnabled(preferences, true);

        GboardPatchesSettingsContract.Screen pairedScreen =
                new GboardClipboardSettingsFeature()
                        .getWebClipboardFeature()
                        .buildScreen(host);
        Assert.assertEquals(0, pairedScreen.getStatusBlocks().size());
        Assert.assertEquals(5, pairedScreen.getRows().size());
        GboardPatchesSettingsContract.ToggleRow pairedPrimary =
                (GboardPatchesSettingsContract.ToggleRow) findRow(pairedScreen, "Clipboard Sync");
        Assert.assertTrue(pairedPrimary.isChecked());
        Assert.assertTrue(pairedPrimary.getSummary().contains("u32.top"));
        Assert.assertEquals(
                "CommandRow",
                findRow(pairedScreen, "Open Web Clipboard").getClass().getSimpleName());
        Assert.assertEquals(
                "CommandRow",
                findRow(pairedScreen, "Sync Now").getClass().getSimpleName());
        Assert.assertEquals(
                "ToggleRow",
                findRow(pairedScreen, "Background Live Sync").getClass().getSimpleName());
        Assert.assertEquals(
                "NavigationRow",
                findRow(pairedScreen, "Connection & Security").getClass().getSimpleName());

        GboardPatchesSettingsContract.Screen connScreen =
                GboardClipboardSyncSettingsSection.forTests().buildConnectionScreen(host, preferences);
        Assert.assertEquals(
                Arrays.asList("Connection", "Manual & Recovery"),
                sectionTitles(connScreen.getSections()));
        Assert.assertEquals(
                "SelectorRow",
                findRow(connScreen, "Server Web Address").getClass().getSimpleName());
        Assert.assertEquals(
                "SelectorRow",
                findRow(connScreen, "Sync Hub Address").getClass().getSimpleName());
        Assert.assertEquals(
                "SelectorRow",
                findRow(connScreen, "Device Sync Token").getClass().getSimpleName());
        Assert.assertEquals(
                "SelectorRow",
                findRow(connScreen, "Recovery Encryption Key").getClass().getSimpleName());
        Assert.assertEquals(
                "CommandRow",
                findRow(connScreen, "Generate New Recovery Key").getClass().getSimpleName());
        Assert.assertEquals(
                "ToggleRow",
                findRow(connScreen, "Sync Sensitive Clips").getClass().getSimpleName());
    }

    private static List<String> sectionTitles(List<GboardPatchesSettingsContract.Section> sections) {
        List<String> titles = new ArrayList<>();
        for (GboardPatchesSettingsContract.Section section : sections) {
            titles.add(section.getTitle());
        }
        return titles;
    }

    private static GboardPatchesSettingsContract.Row findRow(
            GboardPatchesSettingsContract.Screen screen,
            String titlePrefix) {
        for (GboardPatchesSettingsContract.Row row : screen.getRows()) {
            if (row.getTitle().toString().startsWith(titlePrefix)) {
                return row;
            }
        }
        throw new AssertionError("Missing row with title prefix: " + titlePrefix);
    }

    private static void invokeAction(GboardPatchesSettingsContract.Row row) {
        if (row instanceof GboardPatchesSettingsContract.NavigationRow navigationRow) {
            navigationRow.getAction().run();
            return;
        }
        if (row instanceof GboardPatchesSettingsContract.ActionRow actionRow) {
            actionRow.getAction().run();
            return;
        }
        throw new AssertionError("Row is not actionable: " + row.getClass().getSimpleName());
    }

    private static final class CapturingHost extends dev.jason.gboardpatches.extension.settings.GboardPatchesSettingsTestHost {
        private final SharedPreferences preferences;
        private final Map<String, ? extends SharedPreferences> byName;
        private final Context context;
        private GboardPatchesSettingsContract.Feature openedFeature;
        private String openedUrl;

        private CapturingHost(SharedPreferences preferences) {
            this(preferences, Collections.emptyMap());
        }

        private CapturingHost(SharedPreferences preferences,
                Map<String, ? extends SharedPreferences> byName) {
            this.preferences = preferences;
            this.byName = byName;
            this.context = new ContextWrapper(null) {
                @Override
                public Context getApplicationContext() {
                    return this;
                }

                @Override
                public SharedPreferences getSharedPreferences(String name, int mode) {
                    SharedPreferences named = CapturingHost.this.byName.get(name);
                    return named != null ? named : CapturingHost.this.preferences;
                }

                @Override
                public Resources getResources() {
                    return Resources.getSystem();
                }

                @Override
                public String getPackageName() {
                    return "dev.jason.gboardpatches.test";
                }

                @Override
                public ClassLoader getClassLoader() {
                    return CapturingHost.class.getClassLoader();
                }
            };
        }

        @Override
        public Context getContext() {
            return context;
        }

        @Override
        public void refresh() {
        }

        @Override
        public void openExternalUrl(String url) {
            openedUrl = url;
        }

        @Override
        public void openFeature(GboardPatchesSettingsContract.Feature feature) {
            openedFeature = feature;
        }

        @Override
        public void showChoiceDialog(String title, String[] labels, String[] values,
                String currentValue, String customValue, Runnable customAction,
                GboardPatchesSettingsContract.StringValueConsumer valueConsumer) {
        }

        @Override
        public void showPositiveIntegerDialog(String title, String hint, int initialValue,
                GboardPatchesSettingsContract.PositiveIntegerConsumer consumer) {
        }

        @Override
        public void showTextInputDialog(String title, String hint, String initialValue,
                GboardPatchesSettingsContract.TextValueConsumer consumer) {
        }

        @Override
        public void showPreviewDialog(GboardPatchesSettingsContract.PreviewSpec previewSpec) {
        }

        @Override
        public void createTextDocument(String fileName, String mimeType, String text,
                Runnable completionAction) {
        }

        @Override
        public void openTextDocument(String[] mimeTypes,
                GboardPatchesSettingsContract.StringValueConsumer valueConsumer) {
        }
    }

    private static final class InMemorySharedPreferences implements SharedPreferences {
        private final Map<String, Object> values = new HashMap<>();

        @Override
        public Map<String, ?> getAll() {
            return Collections.unmodifiableMap(new HashMap<>(values));
        }

        @Override
        public String getString(String key, String defValue) {
            Object value = values.get(key);
            return value instanceof String ? (String) value : defValue;
        }

        @Override
        @SuppressWarnings("unchecked")
        public Set<String> getStringSet(String key, Set<String> defValues) {
            Object value = values.get(key);
            return value instanceof Set ? (Set<String>) value : defValues;
        }

        @Override
        public int getInt(String key, int defValue) {
            Object value = values.get(key);
            return value instanceof Number ? ((Number) value).intValue() : defValue;
        }

        @Override
        public long getLong(String key, long defValue) {
            Object value = values.get(key);
            return value instanceof Number ? ((Number) value).longValue() : defValue;
        }

        @Override
        public float getFloat(String key, float defValue) {
            Object value = values.get(key);
            return value instanceof Number ? ((Number) value).floatValue() : defValue;
        }

        @Override
        public boolean getBoolean(String key, boolean defValue) {
            Object value = values.get(key);
            return value instanceof Boolean ? (Boolean) value : defValue;
        }

        @Override
        public boolean contains(String key) {
            return values.containsKey(key);
        }

        @Override
        public Editor edit() {
            return new Editor() {
                private final Map<String, Object> pending = new HashMap<>();
                private boolean clearRequested;

                @Override
                public Editor putString(String key, String value) {
                    pending.put(key, value);
                    return this;
                }

                @Override
                public Editor putStringSet(String key, Set<String> values) {
                    pending.put(key, values);
                    return this;
                }

                @Override
                public Editor putInt(String key, int value) {
                    pending.put(key, value);
                    return this;
                }

                @Override
                public Editor putLong(String key, long value) {
                    pending.put(key, value);
                    return this;
                }

                @Override
                public Editor putFloat(String key, float value) {
                    pending.put(key, value);
                    return this;
                }

                @Override
                public Editor putBoolean(String key, boolean value) {
                    pending.put(key, value);
                    return this;
                }

                @Override
                public Editor remove(String key) {
                    pending.put(key, null);
                    return this;
                }

                @Override
                public Editor clear() {
                    clearRequested = true;
                    pending.clear();
                    return this;
                }

                @Override
                public boolean commit() {
                    apply();
                    return true;
                }

                @Override
                public void apply() {
                    if (clearRequested) {
                        values.clear();
                    }
                    for (Map.Entry<String, Object> entry : pending.entrySet()) {
                        if (entry.getValue() == null) {
                            values.remove(entry.getKey());
                        } else {
                            values.put(entry.getKey(), entry.getValue());
                        }
                    }
                }
            };
        }

        @Override
        public void registerOnSharedPreferenceChangeListener(
                OnSharedPreferenceChangeListener listener) {
        }

        @Override
        public void unregisterOnSharedPreferenceChangeListener(
                OnSharedPreferenceChangeListener listener) {
        }
    }
}
