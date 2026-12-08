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

        assertEquals(GboardFrostedGlassSettings.DEFAULT_GPU_KEEPALIVE_FPS,
                GboardFrostedGlassSettings.readGpuKeepAliveFps(prefs));
        assertTrue(GboardFrostedGlassSettings.readGpuKeepAliveIdleCutback(prefs));
        assertTrue(GboardFrostedGlassSettings.writeGpuKeepAliveFps(ctx, 200));
        assertEquals(120, GboardFrostedGlassSettings.readGpuKeepAliveFps(prefs));
        assertTrue(GboardFrostedGlassSettings.writeGpuKeepAliveFps(ctx, 0));
        assertEquals(1, GboardFrostedGlassSettings.readGpuKeepAliveFps(prefs));
        assertTrue(GboardFrostedGlassSettings.writeGpuKeepAliveFps(ctx, 30));
        assertEquals(30, GboardFrostedGlassSettings.readGpuKeepAliveFps(prefs));
        assertTrue(GboardFrostedGlassSettings.writeGpuKeepAliveIdleCutback(ctx, false));
        assertFalse(GboardFrostedGlassSettings.readGpuKeepAliveIdleCutback(prefs));
    }

    @Test public void keepAliveFpsCutsBackOnIdlePowerSaveAndZeroBlur() {
        assertEquals(0, GboardFrostedGlassRuntime.computeKeepAliveFps(60, true, 0L, false, 0));
        assertEquals(60, GboardFrostedGlassRuntime.computeKeepAliveFps(60, true, 200L, false, 32));
        assertEquals(14, GboardFrostedGlassRuntime.computeKeepAliveFps(60, true, 900L, false, 32));
        assertEquals(10, GboardFrostedGlassRuntime.computeKeepAliveFps(20, true, 900L, false, 32));
        assertEquals(0, GboardFrostedGlassRuntime.computeKeepAliveFps(60, true, 2500L, false, 32));
        assertEquals(12, GboardFrostedGlassRuntime.computeKeepAliveFps(60, true, 100L, true, 32));
        assertEquals(0, GboardFrostedGlassRuntime.computeKeepAliveFps(60, true, 1200L, true, 32));
        assertEquals(60, GboardFrostedGlassRuntime.computeKeepAliveFps(60, false, 5000L, false, 32));
        assertEquals(15, GboardFrostedGlassRuntime.computeKeepAliveFps(60, false, 5000L, true, 32));
    }
}
