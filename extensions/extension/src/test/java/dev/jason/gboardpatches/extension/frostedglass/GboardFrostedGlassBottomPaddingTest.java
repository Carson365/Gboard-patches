package dev.jason.gboardpatches.extension.frostedglass;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertSame;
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

    @Test public void filterInputViewBottomPaddingScalesStockBeforeLayout() throws Exception {
        // GBO-29: stock writes must become scaled before requestLayout / measure.
        try (Fixture f = new Fixture()) {
            f.setNavPaddingPercent(40);
            // Bind InputView → window/state the same way apply does before filter runs.
            f.applyPadding();
            assertEquals(40, f.input.getPaddingBottom());
            assertEquals(40, GboardFrostedGlassRuntime.filterInputViewBottomPadding(f.input, 100));
            assertEquals(40, GboardFrostedGlassRuntime.filterInputViewBottomPadding(f.input, 100));
            // Already-scaled write must not ratchet stock down (would become scale(40,40)=16).
            assertEquals(40, GboardFrostedGlassRuntime.filterInputViewBottomPadding(f.input, 40));
            assertEquals(40, GboardFrostedGlassRuntime.filterInputViewBottomPadding(f.input, 100));
            assertEquals(100, f.stockBottom());
        }
    }

    @Test public void applyAdoptsFilterOrphanWithoutRatchetingStock() throws Exception {
        // u32.21 bad open path: filter owned an orphan write snap (stock=100 → scaled 40),
        // then apply created a *second* snap from getPaddingBottom()==40 and ratcheted.
        // Good path = one shared snap; force apply to adopt the orphan.
        try (Fixture f = new Fixture()) {
            f.setNavPaddingPercent(40);
            f.bindPaddingWindow();
            assertEquals(40, GboardFrostedGlassRuntime.filterInputViewBottomPadding(f.input, 100));
            assertEquals(100, f.stockBottom());
            f.input.setPadding(0, 0, 0, 40);
            // Detach from State only — write-snapshot map still holds the real stock baseline.
            Object orphan = f.paddingSnapshots().remove(f.input);
            assertNotNull(orphan);
            f.applyPadding();
            assertEquals(40, f.input.getPaddingBottom());
            assertEquals("Apply must adopt filter orphan; never re-seed stock from scaled padding",
                    100, f.stockBottom());
            assertSame(orphan, f.paddingSnapshots().get(f.input));
            // Further stock writes stay scaled from the shared baseline — no vibrate ratchet.
            assertEquals(40, GboardFrostedGlassRuntime.filterInputViewBottomPadding(f.input, 100));
            assertEquals(100, f.stockBottom());
        }
    }

    @Test public void filterRefusesDownwardStockRatchetFromSpuriousWrites() throws Exception {
        try (Fixture f = new Fixture()) {
            f.setNavPaddingPercent(40);
            f.applyPadding();
            assertEquals(40, GboardFrostedGlassRuntime.filterInputViewBottomPadding(f.input, 100));
            assertEquals(100, f.stockBottom());
            // Spurious smaller write that is not a real stock refresh above scaled target.
            assertEquals(40, GboardFrostedGlassRuntime.filterInputViewBottomPadding(f.input, 30));
            assertEquals(100, f.stockBottom());
            // Real stock refresh above scaled target is allowed.
            assertEquals(32, GboardFrostedGlassRuntime.filterInputViewBottomPadding(f.input, 80));
            assertEquals(80, f.stockBottom());
        }
    }

    @Test public void filterInputViewBottomPaddingPassesThroughAtFullPercent() throws Exception {
        try (Fixture f = new Fixture()) {
            f.setNavPaddingPercent(100);
            f.applyPadding();
            assertEquals(100, GboardFrostedGlassRuntime.filterInputViewBottomPadding(f.input, 100));
            assertEquals(73, GboardFrostedGlassRuntime.filterInputViewBottomPadding(f.input, 73));
        }
    }

    @Test public void imeHeightDeltaTracksPaddingShortfall() {
        assertEquals(60, GboardFrostedGlassRuntime.imeHeightDeltaForPadding(100, 40));
        assertEquals(0, GboardFrostedGlassRuntime.imeHeightDeltaForPadding(40, 40));
        assertEquals(-60, GboardFrostedGlassRuntime.imeHeightDeltaForPadding(40, 100));
    }

    @Test public void clampedContentTopInsetsNeverAllowsTallerThanLockedCoverage() {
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

            f.clearPaddingRelayoutPending();
            f.input.setPadding(0, 0, 0, 100);
            f.applyPadding();
            assertEquals("Must correct stock rewrite to the scaled target in the same apply",
                    40, f.input.getPaddingBottom());
            assertEquals("Stock baseline must stay at Gboard's inset, not the scaled value",
                    100, f.stockBottom());
            assertTrue("Pre-draw must cancel once so layout adopts scaled inset before draw",
                    f.paddingRelayoutPending());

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

            assertFalse("Cancel draw once after padding correction", f.firePreDraw());
            assertFalse(f.paddingRelayoutPending());
            assertEquals(1, f.paddingRelayoutDepth());

            f.input.setPadding(0, 0, 0, 100);
            f.applyPadding();
            assertEquals(50, f.input.getPaddingBottom());
            assertTrue(f.paddingRelayoutPending());
            assertFalse(f.firePreDraw());
            assertEquals(50, f.input.getPaddingBottom());
            assertEquals(100, f.stockBottom());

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

    @Test public void unmeasuredInputViewDoesNotCrushImeToPaddingSizedLock() throws Exception {
        try (Fixture f = new Fixture()) {
            // Pre-layout: height 0. u32.16 pinned InputView to ~padding px and hid the keyboard.
            f.input.layout(0, 0, 0, 0);
            f.setDecorHeight(0);
            f.setNavPaddingPercent(40);
            f.applyPadding();
            assertEquals(40, f.input.getPaddingBottom());
            assertEquals("Must not lock a sub-minimum IME height before measure",
                    -1, f.lockedImeHeight());
            int inputLpHeight = f.input.getLayoutParams().height;
            assertTrue("Must not pin InputView to a padding-sized height",
                    inputLpHeight == ViewGroup.LayoutParams.WRAP_CONTENT
                            || inputLpHeight == ViewGroup.LayoutParams.MATCH_PARENT
                            || inputLpHeight > 120);
        }
    }

    @Test public void paddingScaleLocksWindowHeightWithoutPinningInputView() throws Exception {
        try (Fixture f = new Fixture()) {
            f.setDecorHeight(1000);
            f.input.layout(0, 0, 1000, 1000);
            f.setNavPaddingPercent(40);
            f.applyPadding();
            assertEquals(40, f.input.getPaddingBottom());
            assertEquals(940, f.lockedImeHeight());
            assertEquals(940, f.windowHeight());
            int inputLpHeight = f.input.getLayoutParams().height;
            assertTrue("InputView must not be force-pinned to the locked window height",
                    inputLpHeight != 940);

            f.window.setLayout(WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.WRAP_CONTENT);
            f.clearPaddingRelayoutPending();
            f.input.setPadding(0, 0, 0, 100);
            f.input.layout(0, 0, 1000, 1000);
            f.applyPadding();
            assertEquals(40, f.input.getPaddingBottom());
            assertEquals(940, f.lockedImeHeight());
            assertEquals(940, f.windowHeight());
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
        }
    }

    @Test public void stockRewriteInsetClampHoldsScaledCoverageWithoutInputViewPin()
            throws Exception {
        try (Fixture f = new Fixture()) {
            f.setDecorHeight(1000);
            f.input.layout(0, 0, 1000, 1000);
            f.setNavPaddingPercent(40);
            f.installPreDraw();
            f.applyPadding();
            assertFalse(f.firePreDraw());
            assertTrue(f.firePreDraw());
            assertEquals(940, f.lockedImeHeight());
            assertEquals(940, f.lockedAppImeCoverage());

            List<Integer> exposedCoverages = new ArrayList<>();
            f.window.setLayout(WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.WRAP_CONTENT);
            f.input.setPadding(0, 0, 0, 100);
            f.input.layout(0, 0, 1000, 1000);
            f.setDecorHeight(1000);

            exposedCoverages.add(1000 - GboardFrostedGlassRuntime.clampedContentTopInsets(
                    1000, f.lockedAppImeCoverage(), 0));

            f.applyPadding();
            exposedCoverages.add(f.windowHeight() > 0 ? f.windowHeight() : f.lockedImeHeight());

            InputMethodService.Insets insets = new InputMethodService.Insets();
            insets.contentTopInsets = 0;
            insets.visibleTopInsets = 0;
            f.setDecorHeight(1000);
            f.clampInsets(insets);
            exposedCoverages.add(1000 - insets.contentTopInsets);
            exposedCoverages.add(1000 - insets.visibleTopInsets);

            assertFalse(f.firePreDraw());
            assertTrue(f.firePreDraw());

            for (int coverage : exposedCoverages) {
                assertEquals("Inset clamp + window lock must hold scaled coverage",
                        940, coverage);
            }
            assertEquals(40, f.input.getPaddingBottom());
            assertEquals(940, f.lockedImeHeight());
            assertEquals(940, f.lockedAppImeCoverage());
        }
    }

    @Test public void computeInsetsBeforePaddingFixStillHoldsStickyCoverage() throws Exception {
        // ViewRoot order: layout → onComputeInsets → pre-draw. Stock rewrite can publish a
        // tall frame to computeInsets before applyPadding runs; sticky coverage must clamp.
        try (Fixture f = new Fixture()) {
            f.setDecorHeight(1000);
            f.input.layout(0, 0, 1000, 1000);
            f.setNavPaddingPercent(40);
            f.applyPadding();
            assertEquals(940, f.lockedAppImeCoverage());

            // Simulate Gboard stock rewrite + WRAP_CONTENT growth before our padding fix.
            f.window.setLayout(WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.WRAP_CONTENT);
            f.input.setPadding(0, 0, 0, 100);
            f.input.layout(0, 0, 1000, 1000);
            f.setDecorHeight(1000);

            InputMethodService.Insets insets = new InputMethodService.Insets();
            insets.contentTopInsets = 0;
            insets.visibleTopInsets = 0;
            f.clampInsets(insets);
            assertEquals("contentTop must clamp before padding is re-scaled",
                    60, insets.contentTopInsets);
            assertEquals("visibleTop must clamp before padding is re-scaled",
                    60, insets.visibleTopInsets);
            assertEquals(940, 1000 - insets.contentTopInsets);
            assertEquals(100, f.input.getPaddingBottom());
        }
    }

    @Test public void stickyCoverageSurvivesClearedWindowLock() throws Exception {
        try (Fixture f = new Fixture()) {
            f.setDecorHeight(1000);
            f.input.layout(0, 0, 1000, 1000);
            f.setNavPaddingPercent(40);
            f.applyPadding();
            assertEquals(940, f.lockedAppImeCoverage());

            // Window LP lock cleared but sticky coverage retained (setLayout failure path).
            Field locked = f.stateClass.getDeclaredField("lockedImeHeight");
            locked.setAccessible(true);
            locked.setInt(f.state, -1);
            assertEquals(940, f.lockedAppImeCoverage());

            f.window.setLayout(WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.WRAP_CONTENT);
            f.setDecorHeight(1000);
            InputMethodService.Insets insets = new InputMethodService.Insets();
            insets.contentTopInsets = 0;
            insets.visibleTopInsets = 0;
            f.clampInsets(insets);
            assertEquals(60, insets.contentTopInsets);
            assertEquals(940, 1000 - insets.visibleTopInsets);
        }
    }

    @Test public void stockPaddingRewriteDoesNotRatchetLockDownward() throws Exception {
        // u32.18: stock rewrite with a stale measured height treated (h - stockPad) as
        // content and shrank the lock until the keyboard disappeared.
        try (Fixture f = new Fixture()) {
            f.setDecorHeight(1000);
            f.input.layout(0, 0, 1000, 1000);
            f.setNavPaddingPercent(40);
            f.applyPadding();
            assertEquals(940, f.lockedImeHeight());
            assertEquals(940, f.lockedAppImeCoverage());

            f.window.setLayout(WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.WRAP_CONTENT);
            // Stock rewrite while measured height is still the scaled frame.
            f.input.setPadding(0, 0, 0, 100);
            f.input.layout(0, 0, 1000, 940);
            f.setDecorHeight(940);
            f.applyPadding();
            assertEquals(40, f.input.getPaddingBottom());
            assertEquals("Padding rewrite must not ratchet the window lock down",
                    940, f.lockedImeHeight());
            assertEquals(940, f.lockedAppImeCoverage());
        }
    }

    @Test public void wrapContentAttrsDriftReassertsLockedWindowHeight() throws Exception {
        // API 14+ Type.ime() is the window frame. Configure WRAP_CONTENT must not stick.
        try (Fixture f = new Fixture()) {
            f.setDecorHeight(1000);
            f.input.layout(0, 0, 1000, 1000);
            f.setNavPaddingPercent(40);
            f.applyPadding();
            assertEquals(940, f.lockedImeHeight());
            assertEquals(940, f.windowHeight());

            f.window.setLayout(WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.WRAP_CONTENT);
            assertEquals(WindowManager.LayoutParams.WRAP_CONTENT, f.windowHeight());

            f.reassertIfAttrsDrifted();
            assertEquals("Attrs drift must restore the locked pixel height",
                    940, f.windowHeight());
            assertEquals(940, f.lockedAppImeCoverage());
            ViewGroup.LayoutParams inputLp = f.input.getLayoutParams();
            assertTrue("InputView must not be height-pinned to the lock",
                    inputLp == null || inputLp.height != 940);
        }
    }

    @Test public void clampInsetsRepairsWrapContentAttrsWithoutRaisingCoverage() throws Exception {
        try (Fixture f = new Fixture()) {
            f.setDecorHeight(1000);
            f.input.layout(0, 0, 1000, 1000);
            f.setNavPaddingPercent(40);
            f.applyPadding();
            assertEquals(940, f.lockedAppImeCoverage());

            f.window.setLayout(WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.WRAP_CONTENT);
            f.setDecorHeight(1000);
            InputMethodService.Insets insets = new InputMethodService.Insets();
            insets.contentTopInsets = 0;
            insets.visibleTopInsets = 0;
            f.clampInsets(insets);

            assertEquals(940, f.windowHeight());
            assertEquals(60, insets.contentTopInsets);
            assertEquals(60, insets.visibleTopInsets);
            assertEquals(940, 1000 - insets.contentTopInsets);
        }
    }

    @Test public void disableRestoresTrueStockBottomWithoutFilterRescaling() throws Exception {
        try (Fixture f = new Fixture()) {
            f.setDecorHeight(1000);
            f.input.layout(0, 0, 1000, 1000);
            f.setNavPaddingPercent(40);
            f.applyPadding();
            assertEquals(40, f.input.getPaddingBottom());

            invoke("disable", new Class<?>[]{Window.class}, f.window);
            assertEquals("disable() must restore stock bottom padding without re-scaling",
                    100, f.input.getPaddingBottom());
        }
    }

    @Test public void floatingToDockedRoundTripsDoNotRatchetHeightDownward() throws Exception {
        try (Fixture f = new Fixture()) {
            for (int cycle = 0; cycle < 4; cycle++) {
                f.root.setTag(".keyboard-base-area.keyboard-outline");
                f.setDecorHeight(1000);
                f.input.layout(0, 0, 1000, 1000);
                f.input.setPadding(0, 0, 0, 100);
                f.setNavPaddingPercent(40);

                // Emulate docked apply: clears floatingActive, unlocks stale state, scales docked padding.
                Field floating = f.stateClass.getDeclaredField("floatingActive");
                floating.setAccessible(true);
                if (floating.getBoolean(f.state)) {
                    floating.setBoolean(f.state, false);
                    invoke("unlockImeHeight", new Class<?>[]{Window.class, f.stateClass},
                            f.window, f.state);
                }
                f.applyPadding();
                assertEquals("Docked scaled bottom must stay 40 on cycle " + cycle,
                        40, f.input.getPaddingBottom());
                assertEquals("Docked locked height must stay 940 without ratcheting on cycle " + cycle,
                        940, f.lockedImeHeight());

                // Emulate switch to floating keyboard (smaller floating layout + .keyboard-base-area tag).
                f.root.setTag(".keyboard-base-area");
                f.setDecorHeight(700);
                f.input.layout(0, 0, 1000, 700);
                invoke("reconcileLockedImeHeight", new Class<?>[]{Window.class, f.stateClass},
                        f.window, f.state);
                assertTrue("Floating root must set floatingActive", floating.getBoolean(f.state));
                assertEquals("Floating transition must unlock IME frame height",
                        -1, f.lockedImeHeight());
                invoke("restoreInputPaddings", new Class<?>[]{Window.class, f.stateClass},
                        f.window, f.state);
                assertEquals("Floating restore must restore stock padding",
                        100, f.input.getPaddingBottom());
            }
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

        @SuppressWarnings("unchecked")
        void bindPaddingWindow() throws Exception {
            Field field = GboardFrostedGlassRuntime.class.getDeclaredField("PADDING_VIEWS");
            field.setAccessible(true);
            ((Map<View, Window>) field.get(null)).put(input, window);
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

        void reassertIfAttrsDrifted() throws Exception {
            invoke("reassertLockedImeHeightIfAttrsDrifted",
                    new Class<?>[]{Window.class, stateClass},
                    window, state);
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

        int lockedAppImeCoverage() throws Exception {
            Field field = stateClass.getDeclaredField("lockedAppImeCoverage");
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
