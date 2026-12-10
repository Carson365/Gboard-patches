package dev.jason.gboardpatches.extension.frostedglass;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.app.Activity;
import android.inputmethodservice.InputMethodService;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.view.Window;
import android.view.WindowManager;
import android.widget.FrameLayout;
import com.google.android.libraries.inputmethod.inputview.InputView;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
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

    @Test public void clampedContentTopInsetsNeverAllowsTallerThanLockedCoverage() {
        // decor 1000, locked 940 → apps may not see coverage above 940 (min top = 60).
        assertEquals(60, GboardFrostedGlassRuntime.clampedContentTopInsets(1000, 940, 0));
        assertEquals(60, GboardFrostedGlassRuntime.clampedContentTopInsets(1000, 940, 40));
        assertEquals(80, GboardFrostedGlassRuntime.clampedContentTopInsets(1000, 940, 80));
        assertEquals(0, GboardFrostedGlassRuntime.clampedContentTopInsets(940, 940, 0));
        assertEquals(10, GboardFrostedGlassRuntime.clampedContentTopInsets(0, 940, 10));
        assertEquals(10, GboardFrostedGlassRuntime.clampedContentTopInsets(1000, -1, 10));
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
            assertEquals(-1, f.lockedInputViewHeight());
            assertFalse(f.hasPaddingListenerFields());
        }
    }

    @Test public void paddingScaleLocksImeAndInputViewHeightsSoAppsDoNotSeeStockFlash()
            throws Exception {
        try (Fixture f = new Fixture()) {
            f.setDecorHeight(1000);
            f.input.layout(0, 0, 1000, 1000);
            f.setNavPaddingPercent(40);
            f.applyPadding();
            assertEquals(40, f.input.getPaddingBottom());
            assertEquals("Window height must shrink with the padding shortfall",
                    940, f.lockedImeHeight());
            assertEquals(940, f.windowHeight());
            assertEquals("InputView frame must pin so onComputeInsets top cannot move",
                    940, f.lockedInputViewHeight());
            assertEquals(940, f.input.getLayoutParams().height);

            // Configure-style WRAP_CONTENT unlock attempt, then stock rewrite (Gemini clear).
            f.window.setLayout(WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.WRAP_CONTENT);
            f.clearPaddingRelayoutPending();
            f.input.setPadding(0, 0, 0, 100);
            // Grow InputView as WRAP_CONTENT would under stock padding — must be re-pinned.
            f.input.getLayoutParams().height = ViewGroup.LayoutParams.WRAP_CONTENT;
            f.input.setLayoutParams(f.input.getLayoutParams());
            f.input.layout(0, 0, 1000, 1000);
            f.applyPadding();
            assertEquals(40, f.input.getPaddingBottom());
            assertEquals("Stock rewrite must not grow the pinned IME frame apps size against",
                    940, f.lockedImeHeight());
            assertEquals(940, f.windowHeight());
            assertEquals(940, f.lockedInputViewHeight());
            assertEquals(940, f.input.getLayoutParams().height);
        }
    }

    @Test public void reassertLockSurvivesConfigureWrapContentWithoutPaddingChange()
            throws Exception {
        try (Fixture f = new Fixture()) {
            f.setDecorHeight(800);
            f.input.layout(0, 0, 1000, 800);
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
            assertEquals(750, f.lockedInputViewHeight());
        }
    }

    @Test public void stockRewriteNeverExposesStockSizedInsetBetweenConfigureAndDraw()
            throws Exception {
        try (Fixture f = new Fixture()) {
            f.setDecorHeight(1000);
            f.input.layout(0, 0, 1000, 1000);
            f.setNavPaddingPercent(40);
            f.installPreDraw();
            f.applyPadding();
            assertFalse(f.firePreDraw()); // cancel once after first scale
            assertTrue(f.firePreDraw()); // stable scaled frame
            assertEquals(940, f.lockedImeHeight());

            List<Integer> exposedCoverages = new ArrayList<>();
            // Simulate Gboard configure WRAP_CONTENT + stock padding before our apply/draw.
            f.window.setLayout(WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.WRAP_CONTENT);
            f.input.setPadding(0, 0, 0, 100);
            f.input.getLayoutParams().height = ViewGroup.LayoutParams.WRAP_CONTENT;
            f.input.setLayoutParams(f.input.getLayoutParams());
            f.input.layout(0, 0, 1000, 1000);
            f.setDecorHeight(1000);

            // Interim: before apply, a naive inset consumer would see stock coverage.
            exposedCoverages.add(1000 - GboardFrostedGlassRuntime.clampedContentTopInsets(
                    1000, f.lockedImeHeight(), 0));

            f.applyPadding();
            exposedCoverages.add(f.windowHeight() > 0 ? f.windowHeight() : f.lockedImeHeight());
            exposedCoverages.add(f.input.getLayoutParams().height);

            InputMethodService.Insets insets = new InputMethodService.Insets();
            insets.contentTopInsets = 0;
            insets.visibleTopInsets = 0;
            // Decor still reports the tall interim height; clamp must hold coverage at 940.
            f.setDecorHeight(1000);
            f.clampInsets(insets);
            exposedCoverages.add(1000 - insets.contentTopInsets);
            exposedCoverages.add(1000 - insets.visibleTopInsets);

            assertFalse(f.firePreDraw());
            assertTrue(f.firePreDraw());

            for (int coverage : exposedCoverages) {
                assertEquals("No interim stock-sized coverage may reach apps after first lock",
                        940, coverage);
            }
            assertEquals(40, f.input.getPaddingBottom());
            assertEquals(940, f.lockedImeHeight());
            assertEquals(940, f.lockedInputViewHeight());
        }
    }

    @Test public void contentResizeUpdatesPinsWithoutWrapContentUnlock() throws Exception {
        try (Fixture f = new Fixture()) {
            f.setDecorHeight(1000);
            f.input.layout(0, 0, 1000, 1000);
            f.setNavPaddingPercent(40);
            f.installPreDraw();
            f.applyPadding();
            assertFalse(f.firePreDraw());
            assertTrue(f.firePreDraw());
            assertEquals(940, f.lockedImeHeight());
            int content = f.lockedContentHeight();
            assertTrue(content > 0);

            // Candidate collapse + stock rewrite (the on-device path), shorter content.
            f.clearPaddingRelayoutPending();
            int shorterContent = content - 80;
            f.input.getLayoutParams().height = ViewGroup.LayoutParams.WRAP_CONTENT;
            f.input.setLayoutParams(f.input.getLayoutParams());
            f.input.setPadding(0, 0, 0, 100);
            f.input.layout(0, 0, 1000, shorterContent + 100);
            f.setDecorHeight(shorterContent + 100);
            f.applyPadding();
            assertEquals(40, f.input.getPaddingBottom());
            assertEquals(shorterContent, f.lockedContentHeight());
            assertEquals(shorterContent + 40, f.lockedInputViewHeight());
            assertTrue("Content resize must keep an IME height pin", f.lockedImeHeight() > 0);
            assertEquals("Must not unlock window to WRAP_CONTENT on content resize",
                    f.lockedImeHeight(), f.windowHeight());
            assertFalse("Window must stay pinned (not WRAP_CONTENT)",
                    f.windowHeight() == WindowManager.LayoutParams.WRAP_CONTENT);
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

        void clampInsets(InputMethodService.Insets insets) throws Exception {
            invoke("clampInsetsForState",
                    new Class<?>[]{Window.class, stateClass, InputMethodService.Insets.class},
                    window, state, insets);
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

        int lockedInputViewHeight() throws Exception {
            Field field = stateClass.getDeclaredField("lockedInputViewHeight");
            field.setAccessible(true);
            return field.getInt(state);
        }

        int lockedContentHeight() throws Exception {
            Field field = stateClass.getDeclaredField("lockedContentHeight");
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
