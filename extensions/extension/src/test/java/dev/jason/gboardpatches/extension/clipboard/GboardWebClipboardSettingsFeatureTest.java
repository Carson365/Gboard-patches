package dev.jason.gboardpatches.extension.clipboard;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;
import android.content.res.Resources;

import org.junit.Assert;
import org.junit.Test;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

import dev.jason.gboardpatches.extension.settings.GboardPatchesSettingsContract;
import dev.jason.gboardpatches.extension.webclipboard.WebClipboardPreferences;

public final class GboardWebClipboardSettingsFeatureTest {
    @Test
    public void syncAddressesRemainEditableAndEnforceTransportSecurity() {
        InMemorySharedPreferences preferences = new InMemorySharedPreferences();
        WebClipboardPreferences.ensureDefaults(preferences);
        WebClipboardPreferences.setEnabled(preferences, false);
        CapturingHost host = new CapturingHost(preferences);

        GboardPatchesSettingsContract.Screen connScreen =
                GboardClipboardSyncSettingsSection.forTests().buildConnectionScreen(host, preferences);

        GboardPatchesSettingsContract.SelectorRow hubUrlRow =
                findSelectorRow(connScreen, "Sync Hub Address");
        GboardPatchesSettingsContract.SelectorRow webUrlRow =
                findSelectorRow(connScreen, "Server Web Address");

        Assert.assertTrue("Sync Hub Address should remain editable when off", hubUrlRow.isEnabled());
        Assert.assertTrue("Server Web Address should remain editable when off", webUrlRow.isEnabled());

        Assert.assertTrue(WebClipboardPreferences.isSecureOrTailscaleUrl("https://u32.top"));
        Assert.assertTrue(WebClipboardPreferences.isSecureOrTailscaleUrl("http://100.73.187.54:4180"));
        Assert.assertTrue(WebClipboardPreferences.isSecureOrTailscaleUrl("http://box.ts.net"));
        Assert.assertTrue(WebClipboardPreferences.isSecureOrTailscaleUrl("http://localhost:4100"));
        Assert.assertFalse(WebClipboardPreferences.isSecureOrTailscaleUrl("http://u32.top"));
        Assert.assertFalse(WebClipboardPreferences.isSecureOrTailscaleUrl("http://192.168.1.25:4180"));

        WebClipboardPreferences.setWebUrl(preferences, "clip.example.org");
        Assert.assertEquals("https://clip.example.org", WebClipboardPreferences.getWebUrl(preferences));
    }

    @Test
    public void pairingStateNonceConsumesOnceAndPrimaryRowCarriesOffStatus() {
        InMemorySharedPreferences preferences = new InMemorySharedPreferences();
        WebClipboardPreferences.ensureDefaults(preferences);
        CapturingHost host = new CapturingHost(preferences);

        String state = WebClipboardPreferences.issuePairingState(preferences);
        Assert.assertTrue(WebClipboardPreferences.validateAndConsumePairingState(preferences, state));
        Assert.assertFalse(WebClipboardPreferences.validateAndConsumePairingState(preferences, state));

        GboardPatchesSettingsContract.Screen screen =
                new GboardWebClipboardSettingsFeature().buildScreen(host);
        Assert.assertTrue(screen.getHeaderSummary().contains("Sync clipboard"));
        Assert.assertEquals("Off",
                ((GboardPatchesSettingsContract.ToggleRow) screen.getRows().get(0)).getSummary());
    }

    @Test
    public void recoveryKeyRowGeneratesInDialogWithoutSavingUntilConfirmed() {
        InMemorySharedPreferences preferences = new InMemorySharedPreferences();
        WebClipboardPreferences.ensureDefaults(preferences);
        WebClipboardPreferences.setHubLastTsMs(preferences, 123456789L);
        CapturingHost host = new CapturingHost(preferences);

        GboardPatchesSettingsContract.Screen initial =
                GboardClipboardSyncSettingsSection.forTests().buildConnectionScreen(host, preferences);
        GboardPatchesSettingsContract.SelectorRow keyRow =
                findSelectorRow(initial, "Recovery Encryption Key");
        Assert.assertEquals("Not set", keyRow.getCurrentValue());

        for (GboardPatchesSettingsContract.Row row : initial.getRows()) {
            Assert.assertNotEquals("Generate New Recovery Key", row.getTitle().toString());
        }

        keyRow.getAction().run();
        Assert.assertEquals("Generate new", host.lastSecretNeutralLabel);
        Assert.assertNotNull(host.lastSecretGenerator);
        Assert.assertNotNull(host.lastSecretConsumer);

        String generated = host.lastSecretGenerator.generate();
        Assert.assertTrue(generated.startsWith("u32k1_"));
        Assert.assertFalse("Generating a candidate key must not save before Save",
                WebClipboardPreferences.hasHubE2eeKey(preferences));

        boolean rejected = false;
        try {
            host.lastSecretConsumer.accept("not-a-valid-key");
        } catch (IllegalArgumentException expected) {
            rejected = true;
        }
        Assert.assertTrue("Invalid key must propagate IllegalArgumentException for inline dialog error", rejected);
        Assert.assertFalse(WebClipboardPreferences.hasHubE2eeKey(preferences));

        host.lastSecretConsumer.accept(generated);
        Assert.assertTrue(WebClipboardPreferences.hasHubE2eeKey(preferences));
        Assert.assertEquals(16, WebClipboardPreferences.getHubE2eeKeyFingerprint(preferences).length());
        Assert.assertEquals(0L, WebClipboardPreferences.getHubLastTsMs(preferences));

        GboardPatchesSettingsContract.Screen updated =
                GboardClipboardSyncSettingsSection.forTests().buildConnectionScreen(host, preferences);
        GboardPatchesSettingsContract.SelectorRow updatedKeyRow =
                findSelectorRow(updated, "Recovery Encryption Key");
        Assert.assertEquals("Set", updatedKeyRow.getCurrentValue());
    }

    @Test
    public void applyPairingBundleParsesU32ClipUriWithWebAndRejectsInsecureHttp() {
        InMemorySharedPreferences preferences = new InMemorySharedPreferences();
        WebClipboardPreferences.ensureDefaults(preferences);
        String key = dev.jason.gboardpatches.extension.webclipboard.U32ClipCrypto.generateRoomKey();
        String uri = "u32clip://pair?hub=https%3A%2F%2Fu32.top&web=https%3A%2F%2Fu32.top&token=clip_abc123&key="
                + key + "&device=Pixel+9+Pro+XL";

        WebClipboardPreferences.PairingResult res =
                WebClipboardPreferences.applyPairingBundle(preferences, uri);

        Assert.assertEquals(5, res.updatedFields);
        Assert.assertTrue(WebClipboardPreferences.isHubEnabled(preferences));
        Assert.assertEquals("https://u32.top", WebClipboardPreferences.getHubUrl(preferences));
        Assert.assertEquals("https://u32.top", WebClipboardPreferences.getWebUrl(preferences));
        Assert.assertEquals("clip_abc123", WebClipboardPreferences.getHubToken(preferences));
        Assert.assertEquals(key, WebClipboardPreferences.getHubE2eeKey(preferences));
        Assert.assertEquals("Pixel 9 Pro XL", WebClipboardPreferences.getHubDevice(preferences));

        boolean rejected = false;
        try {
            WebClipboardPreferences.applyPairingBundle(
                    preferences,
                    "u32clip://pair?hub=http%3A%2F%2Fevil.example.com&token=clip_1");
        } catch (IllegalArgumentException expected) {
            rejected = true;
        }
        Assert.assertTrue("Insecure non-Tailscale http URL must be rejected", rejected);
    }

    @Test
    public void streamlinedScreenShowsCleanControlsWithoutDevJargon() {
        InMemorySharedPreferences preferences = new InMemorySharedPreferences();
        WebClipboardPreferences.ensureDefaults(preferences);
        WebClipboardPreferences.setHubEnabled(preferences, false);
        CapturingHost host = new CapturingHost(preferences);

        GboardPatchesSettingsContract.Screen offScreen =
                new GboardWebClipboardSettingsFeature().buildScreen(host);
        Assert.assertEquals(1, offScreen.getSections().size());
        Assert.assertEquals(3, offScreen.getRows().size());
        Assert.assertEquals(0, offScreen.getStatusBlocks().size());

        String key = dev.jason.gboardpatches.extension.webclipboard.U32ClipCrypto.generateRoomKey();
        WebClipboardPreferences.setHubToken(preferences, "clip_test123");
        WebClipboardPreferences.setHubE2eeKey(preferences, key);
        WebClipboardPreferences.setHubEnabled(preferences, true);
        GboardPatchesSettingsContract.Screen pairedScreen =
                new GboardWebClipboardSettingsFeature().buildScreen(host);
        Assert.assertEquals(0, pairedScreen.getStatusBlocks().size());
        String primarySummary = ((GboardPatchesSettingsContract.ToggleRow) pairedScreen.getRows().get(0)).getSummary();
        Assert.assertFalse(primarySummary.contains("kfp"));
        Assert.assertTrue(primarySummary.contains("Active"));
        Assert.assertEquals(5, pairedScreen.getRows().size());
    }

    private static GboardPatchesSettingsContract.SelectorRow findSelectorRow(
            GboardPatchesSettingsContract.Screen screen,
            String titlePrefix) {
        for (GboardPatchesSettingsContract.Row row : screen.getRows()) {
            if (row instanceof GboardPatchesSettingsContract.SelectorRow selectorRow
                    && row.getTitle().toString().startsWith(titlePrefix)) {
                return selectorRow;
            }
        }
        throw new AssertionError("Missing selector row with title prefix: " + titlePrefix);
    }

    private static final class CapturingHost extends dev.jason.gboardpatches.extension.settings.GboardPatchesSettingsTestHost {
        private final SharedPreferences preferences;
        private final Context context;
        private String lastSecretNeutralLabel;
        private GboardPatchesSettingsContract.SecretGenerator lastSecretGenerator;
        private GboardPatchesSettingsContract.TextValueConsumer lastSecretConsumer;

        private CapturingHost(SharedPreferences preferences) {
            this.preferences = preferences;
            this.context = new ContextWrapper(null) {
                @Override
                public Context getApplicationContext() {
                    return this;
                }

                @Override
                public SharedPreferences getSharedPreferences(String name, int mode) {
                    return CapturingHost.this.preferences;
                }

                @Override
                public Resources getResources() {
                    return Resources.getSystem();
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
        public void openFeature(GboardPatchesSettingsContract.Feature feature) {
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
        public void showSecretInputDialog(String title, String hint, String initialValue,
                String neutralLabel, GboardPatchesSettingsContract.SecretGenerator neutralGenerator,
                GboardPatchesSettingsContract.TextValueConsumer consumer) {
            this.lastSecretNeutralLabel = neutralLabel;
            this.lastSecretGenerator = neutralGenerator;
            this.lastSecretConsumer = consumer;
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
