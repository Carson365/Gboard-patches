package dev.jason.gboardpatches.extension.frostedglass;

import static org.junit.Assert.*;

import android.content.Context;
import android.content.SharedPreferences;
import dev.jason.gboardpatches.extension.settings.GboardPatchesSettings;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.ConscryptMode;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
public final class GboardFrostedGlassSettingsTest {
    @Test public void navPaddingPercentGpuKeepAlivePreferWindowBlurAndZeroBlurPersist() {
        Context ctx = RuntimeEnvironment.getApplication();
        SharedPreferences prefs = GboardPatchesSettings.preferences(ctx);
        assertTrue(GboardFrostedGlassSettings.writeBlurStrength(ctx, 0));
        assertEquals(0, GboardFrostedGlassSettings.readBlurStrength(prefs));
        assertEquals(0, GboardFrostedGlassSettings.blurStrengthToRadiusPx(0));

        assertTrue(GboardFrostedGlassSettings.writeNavPaddingPercent(ctx, 40));
        assertEquals(40, GboardFrostedGlassSettings.readNavPaddingPercent(prefs));
        assertTrue(GboardFrostedGlassSettings.writeNavPaddingPercent(ctx, -5));
        assertEquals(0, GboardFrostedGlassSettings.readNavPaddingPercent(prefs));

        assertTrue(GboardFrostedGlassSettings.writeGpuKeepAlive(ctx, true));
        assertTrue(GboardFrostedGlassSettings.readGpuKeepAlive(prefs));
        assertTrue(GboardFrostedGlassSettings.writePreferWindowBlur(ctx, true));
        assertTrue(GboardFrostedGlassSettings.readPreferWindowBlur(prefs));
    }
}
