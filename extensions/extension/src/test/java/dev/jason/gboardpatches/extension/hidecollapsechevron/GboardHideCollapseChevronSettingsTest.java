package dev.jason.gboardpatches.extension.hidecollapsechevron;

import android.content.SharedPreferences;

import org.junit.Assert;
import org.junit.Test;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

public final class GboardHideCollapseChevronSettingsTest {
    @Test
    public void defaultsToEnabledHideBackMode() {
        InMemorySharedPreferences preferences = new InMemorySharedPreferences();

        Assert.assertTrue(GboardHideCollapseChevronSettings.readEnabled(preferences));
        Assert.assertEquals(
                GboardHideCollapseChevronSettings.MODE_HIDE_BACK,
                GboardHideCollapseChevronSettings.readMode(preferences));
        Assert.assertFalse(
                GboardHideCollapseChevronSettings.isHideBarMode(
                        GboardHideCollapseChevronSettings.readMode(preferences)));
    }

    @Test
    public void malformedModeFallsBackToHideBack() {
        InMemorySharedPreferences preferences = new InMemorySharedPreferences();
        preferences.values.put(GboardHideCollapseChevronSettings.PREF_KEY_MODE, "nope");
        Assert.assertEquals(
                GboardHideCollapseChevronSettings.MODE_HIDE_BACK,
                GboardHideCollapseChevronSettings.readMode(preferences));
    }

    @Test
    public void ensureDefaultsWritesMissingKeysAndPreservesExisting() {
        InMemorySharedPreferences preferences = new InMemorySharedPreferences();
        GboardHideCollapseChevronSettings.ensureDefaults(preferences);
        Assert.assertEquals(
                Boolean.TRUE,
                preferences.values.get(GboardHideCollapseChevronSettings.PREF_KEY_ENABLED));
        Assert.assertEquals(
                GboardHideCollapseChevronSettings.MODE_HIDE_BACK,
                preferences.values.get(GboardHideCollapseChevronSettings.PREF_KEY_MODE));

        preferences.values.put(GboardHideCollapseChevronSettings.PREF_KEY_ENABLED, Boolean.FALSE);
        preferences.values.put(
                GboardHideCollapseChevronSettings.PREF_KEY_MODE,
                GboardHideCollapseChevronSettings.MODE_HIDE_BAR);
        GboardHideCollapseChevronSettings.ensureDefaults(preferences);
        Assert.assertEquals(
                Boolean.FALSE,
                preferences.values.get(GboardHideCollapseChevronSettings.PREF_KEY_ENABLED));
        Assert.assertEquals(
                GboardHideCollapseChevronSettings.MODE_HIDE_BAR,
                preferences.values.get(GboardHideCollapseChevronSettings.PREF_KEY_MODE));
    }

    @Test
    public void normalizeModeAcceptsHideBarOnly() {
        Assert.assertEquals(
                GboardHideCollapseChevronSettings.MODE_HIDE_BAR,
                GboardHideCollapseChevronSettings.normalizeMode(
                        GboardHideCollapseChevronSettings.MODE_HIDE_BAR));
        Assert.assertEquals(
                GboardHideCollapseChevronSettings.MODE_HIDE_BACK,
                GboardHideCollapseChevronSettings.normalizeMode(null));
        Assert.assertTrue(
                GboardHideCollapseChevronSettings.isHideBarMode(
                        GboardHideCollapseChevronSettings.MODE_HIDE_BAR));
    }

    private static final class InMemorySharedPreferences implements SharedPreferences {
        final Map<String, Object> values = new HashMap<>();

        @Override
        public Map<String, ?> getAll() {
            return Collections.unmodifiableMap(values);
        }

        @Override
        public String getString(String key, String defValue) {
            Object value = values.get(key);
            return value instanceof String ? (String) value : defValue;
        }

        @Override
        public Set<String> getStringSet(String key, Set<String> defValues) {
            Object value = values.get(key);
            if (value instanceof Set<?> set) {
                @SuppressWarnings("unchecked")
                Set<String> strings = (Set<String>) set;
                return strings;
            }
            return defValues;
        }

        @Override
        public int getInt(String key, int defValue) {
            Object value = values.get(key);
            return value instanceof Integer ? (Integer) value : defValue;
        }

        @Override
        public long getLong(String key, long defValue) {
            Object value = values.get(key);
            return value instanceof Long ? (Long) value : defValue;
        }

        @Override
        public float getFloat(String key, float defValue) {
            Object value = values.get(key);
            return value instanceof Float ? (Float) value : defValue;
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
                private boolean clear;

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
                    pending.put(key, this);
                    return this;
                }

                @Override
                public Editor clear() {
                    clear = true;
                    return this;
                }

                @Override
                public boolean commit() {
                    apply();
                    return true;
                }

                @Override
                public void apply() {
                    if (clear) {
                        values.clear();
                    }
                    for (Map.Entry<String, Object> entry : pending.entrySet()) {
                        if (entry.getValue() == this) {
                            values.remove(entry.getKey());
                        } else {
                            values.put(entry.getKey(), entry.getValue());
                        }
                    }
                    pending.clear();
                    clear = false;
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
