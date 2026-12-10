package dev.jason.gboardpatches.extension.frostedglass;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.app.Activity;
import android.view.View;
import android.view.ViewTreeObserver;
import android.view.Window;
import android.view.WindowManager;
import android.widget.FrameLayout;
import com.google.android.libraries.inputmethod.inputview.InputView;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Map;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.ConscryptMode;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
public final class GboardFrostedGlassBottomPaddingTest {
    @Test public void scaleNavPaddingBottomMatchesPercentAndClamps() {
        assertEquals(100, GboardFrostedGlassRuntime.scaleNavPaddingBottom(100, 100));
        assertEquals(100, GboardFrostedGlassRuntime.scaleNavPaddingBottom(100, 150));
        assertEquals(0, GboardFrostedGlassRuntime.scaleNavPaddingBottom(100, 0));
        assertEquals(0, GboardFrostedGlassRuntime.scaleNavPaddingBottom(100, -10));
        assertEquals(50, GboardFrostedGlassRuntime.scaleNavPaddingBottom(100, 50));
        assertEquals(40, GboardFrostedGlassRuntime.scaleNavPaddingBottom(100, 40));
        assertEquals(0, GboardFrostedGlassRuntime.scaleNavPaddingBottom(0, 40));
    }

    @Test public void imeHeightDeltaTracksPaddingShortfall() {
        assertEquals(60, GboardFrostedGlassRuntime.imeHeightDeltaForPadding(100, 40));
        assertEquals(0, GboardFrostedGlassRuntime.imeHeightDeltaForPadding(40, 40));
        assertEquals(-60, GboardFrostedGlassRuntime.imeHeightDeltaForPadding(40, 100));
    }

    @Test public void stockInsetRewriteIsRescaledWithoutRatchetingStockDown() throws Exception {
        try (Fixture f = new Fixture()) {
            f.setNavPaddingPercent(40);
            f.applyPadding();
            assertEquals(40, f.input.getPaddingBottom());
            assertEquals(100, f.stockBottom());
            assertTrue(f.paddingRelayoutPending());

            // Gboard re-applies the stock nav inset on composition/candidate layout (Gemini clear).
            f.clearPaddingRelayoutPending();
            f.input.setPadding(0, 0, 0, 100);
            f.applyPadding();
            assertEquals("Must correct stock rewrite to the scaled target in the same apply",
                    40, f.input.getPaddingBottom());
            assertEquals("Stock baseline must stay at Gboard's inset, not the scaled value",
                    100, f.stockBottom());
            assertTrue("Pre-draw must cancel once so layout adopts scaled inset before draw",
                    f.paddingRelayoutPending());

            // A desynced read of our own scaled padding must not become the new stock.
            f.clearPaddingRelayoutPending();
            f.setLastAppliedBottom(999);
            f.input.setPadding(0, 0, 0, 40);
            f.applyPadding();
            assertEquals(40, f.input.getPaddingBottom());
            assertEquals(100, f.stockBottom());
            assertFalse("Already at scaled target — no extra relayout fight",
                    f.paddingRelayoutPending());
        }
    }

    @Test public void preDrawCancelsOnceAfterStockRewriteThenDrawsScaled() throws Exception {
        try (Fixture f = new Fixture()) {
            f.setNavPaddingPercent(50);
            f.installPreDraw();
            f.applyPadding();
            assertEquals(50, f.input.getPaddingBottom());
            assertTrue(f.paddingRelayoutPending());

            // First pre-draw after a correction cancels so measure/layout see scaled padding.
            assertFalse("Cancel draw once after padding correction", f.firePreDraw());
            assertFalse(f.paddingRelayoutPending());
            assertEquals(1, f.paddingRelayoutDepth());

            // Simulate Gboard's candidate-collapse stock rewrite after configure settled.
            f.input.setPadding(0, 0, 0, 100);
            f.applyPadding();
            assertEquals(50, f.input.getPaddingBottom());
            assertTrue(f.paddingRelayoutPending());
            assertFalse(f.firePreDraw());
            assertEquals(50, f.input.getPaddingBottom());
            assertEquals(100, f.stockBottom());

            // Stable scaled padding must not keep cancelling (that prolonged the glitch).
            assertTrue("Second pre-draw proceeds once padding is stable", f.firePreDraw());
            assertEquals(0, f.paddingRelayoutDepth());
            assertFalse(f.paddingRelayoutPending());
            assertFalse("Must not install mid-layout InputView listeners", f.hasPaddingListenerFields());
        }
    }

    @Test public void fullPaddingRestoresStockWithoutListenerFight() throws Exception {
        try (Fixture f = new Fixture()) {
            f.setNavPaddingPercent(30);
            f.applyPadding();
            assertEquals(30, f.input.getPaddingBottom());
            assertTrue(f.paddingRelayoutPending());

            f.setNavPaddingPercent(100);
            f.applyPadding();
            assertEquals(100, f.input.getPaddingBottom());
            assertTrue(f.paddingSnapshots().isEmpty());
            assertTrue("Restoring stock also requests one clean relayout", f.paddingRelayoutPending());
            assertEquals("100% must unlock any pinned IME frame", -1, f.lockedImeHeight());
            assertFalse(f.hasPaddingListenerFields());
        }
    }

    @Test public void paddingScaleLocksImeHeightInLockstepSoAppsDoNotSeeStockFlash()
            throws Exception {
        try (Fixture f = new Fixture()) {
            f.setDecorHeight(1000);
            f.setNavPaddingPercent(40);
            f.applyPadding();
            assertEquals(40, f.input.getPaddingBottom());
            assertEquals("Window height must shrink with the padding shortfall",
                    940, f.lockedImeHeight());
            assertEquals(940, f.windowHeight());

            // Configure-style WRAP_CONTENT unlock attempt, then stock rewrite (Gemini clear).
            f.window.setLayout(WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.WRAP_CONTENT);
            f.clearPaddingRelayoutPending();
            f.input.setPadding(0, 0, 0, 100);
            f.applyPadding();
            assertEquals(40, f.input.getPaddingBottom());
            assertEquals("Stock rewrite must not grow the pinned IME frame apps size against",
                    940, f.lockedImeHeight());
            assertEquals(940, f.windowHeight());
        }
    }

    @Test public void reassertLockSurvivesConfigureWrapContentWithoutPaddingChange()
            throws Exception {
        try (Fixture f = new Fixture()) {
            f.setDecorHeight(800);
            f.setNavPaddingPercent(50);
            f.applyPadding();
            assertEquals(750, f.lockedImeHeight());

            f.window.setLayout(WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.WRAP_CONTENT);
            f.clearPaddingRelayoutPending();
            f.applyPadding();
            assertEquals(50, f.input.getPaddingBottom());
            assertEquals(750, f.lockedImeHeight());
            assertEquals(750, f.windowHeight());
        }
    }

    private static final class Fixture implements AutoCloseable {
        final ActivityController<Activity> controller =
                Robolectric.buildActivity(Activity.class).setup().visible();
        final Window window = controller.get().getWindow();
        final InputView input = new InputView(controller.get());
        final FrameLayout root = new FrameLayout(controller.get());
        final Class<?> stateClass;
        final Object state;

        Fixture() throws Exception {
            input.setPadding(0, 0, 0, 100);
            root.setTag(".keyboard-base-area.keyboard-outline");
            input.addView(root, new FrameLayout.LayoutParams(1000, 600));
            controller.get().setContentView(input);
            input.layout(0, 0, 1000, 1000);
            root.layout(0, 300, 1000, 900);
            stateClass = Class.forName(GboardFrostedGlassRuntime.class.getName() + "$State");
            state = invoke("stateFor", new Class<?>[]{Window.class}, window);
        }

        void setNavPaddingPercent(int percent) throws Exception {
            Field field = stateClass.getDeclaredField("navPaddingPercent");
            field.setAccessible(true);
            field.setInt(state, percent);
            Field loaded = stateClass.getDeclaredField("settingsLoaded");
            loaded.setAccessible(true);
            loaded.setBoolean(state, true);
        }

        void setDecorHeight(int height) throws Exception {
            View decor = window.getDecorView();
            decor.layout(0, 0, 1000, height);
        }

        void applyPadding() throws Exception {
            invoke("applyInputBottomPadding",
                    new Class<?>[]{Window.class, View.class, stateClass},
                    window, root, state);
        }

        void installPreDraw() throws Exception {
            invoke("installPreDrawObserver",
                    new Class<?>[]{Window.class, android.content.Context.class, View.class, stateClass},
                    window, controller.get(), window.getDecorView(), state);
        }

        boolean firePreDraw() throws Exception {
            Field field = stateClass.getDeclaredField("preDrawObserver");
            field.setAccessible(true);
            ViewTreeObserver.OnPreDrawListener listener =
                    (ViewTreeObserver.OnPreDrawListener) field.get(state);
            return listener.onPreDraw();
        }

        int stockBottom() throws Exception {
            return snapshot().stockBottom;
        }

        void setLastAppliedBottom(int value) throws Exception {
            Field field = snapshot().snap.getClass().getDeclaredField("lastAppliedBottom");
            field.setAccessible(true);
            field.setInt(snapshot().snap, value);
        }

        boolean paddingRelayoutPending() throws Exception {
            Field field = stateClass.getDeclaredField("paddingRelayoutPending");
            field.setAccessible(true);
            return field.getBoolean(state);
        }

        void clearPaddingRelayoutPending() throws Exception {
            Field field = stateClass.getDeclaredField("paddingRelayoutPending");
            field.setAccessible(true);
            field.setBoolean(state, false);
            Field depth = stateClass.getDeclaredField("paddingRelayoutDepth");
            depth.setAccessible(true);
            depth.setInt(state, 0);
        }

        int paddingRelayoutDepth() throws Exception {
            Field field = stateClass.getDeclaredField("paddingRelayoutDepth");
            field.setAccessible(true);
            return field.getInt(state);
        }

        int lockedImeHeight() throws Exception {
            Field field = stateClass.getDeclaredField("lockedImeHeight");
            field.setAccessible(true);
            return field.getInt(state);
        }

        int windowHeight() {
            return window.getAttributes().height;
        }

        boolean hasPaddingListenerFields() throws Exception {
            try {
                stateClass.getDeclaredField("inputPaddingListener");
                return true;
            } catch (NoSuchFieldException absent) {
                return false;
            }
        }

        @SuppressWarnings("unchecked")
        Map<View, Object> paddingSnapshots() throws Exception {
            Field field = stateClass.getDeclaredField("originalInputPaddings");
            field.setAccessible(true);
            return (Map<View, Object>) field.get(state);
        }

        InputPaddingSnapshotAccess snapshot() throws Exception {
            Object snap = paddingSnapshots().get(input);
            Field stock = snap.getClass().getDeclaredField("stockBottom");
            stock.setAccessible(true);
            return new InputPaddingSnapshotAccess(snap, stock.getInt(snap));
        }

        @Override public void close() throws Exception {
            invoke("disable", new Class<?>[]{Window.class}, window);
            controller.pause().stop().destroy();
        }
    }

    private static final class InputPaddingSnapshotAccess {
        final Object snap;
        final int stockBottom;

        InputPaddingSnapshotAccess(Object snap, int stockBottom) {
            this.snap = snap;
            this.stockBottom = stockBottom;
        }
    }

    private static Object invoke(String name, Class<?>[] types, Object... args) throws Exception {
        Method method = GboardFrostedGlassRuntime.class.getDeclaredMethod(name, types);
        method.setAccessible(true);
        return method.invoke(null, args);
    }
}
