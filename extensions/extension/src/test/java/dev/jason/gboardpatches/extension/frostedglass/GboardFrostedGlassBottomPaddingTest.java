package dev.jason.gboardpatches.extension.frostedglass;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.app.Activity;
import android.view.View;
import android.view.Window;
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
import org.robolectric.shadows.ShadowLooper;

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

    @Test public void stockInsetRewriteIsRescaledWithoutRatchetingStockDown() throws Exception {
        try (Fixture f = new Fixture()) {
            f.stateNavPaddingPercent(40);
            f.applyPadding();
            assertEquals(40, f.input.getPaddingBottom());
            assertEquals(100, f.stockBottom());

            // Gboard re-applies the stock nav inset on composition/candidate layout (Gemini clear).
            f.input.setPadding(0, 0, 0, 100);
            f.applyPadding();
            assertEquals("Must correct stock rewrite to the scaled target in the same apply",
                    40, f.input.getPaddingBottom());
            assertEquals("Stock baseline must stay at Gboard's inset, not the scaled value",
                    100, f.stockBottom());

            // A desynced read of our own scaled padding must not become the new stock.
            f.setLastAppliedBottom(999);
            f.input.setPadding(0, 0, 0, 40);
            f.applyPadding();
            assertEquals(40, f.input.getPaddingBottom());
            assertEquals(100, f.stockBottom());
        }
    }

    @Test public void layoutListenerCorrectsStockRewriteBeforeTrailingFrame() throws Exception {
        try (Fixture f = new Fixture()) {
            f.stateNavPaddingPercent(50);
            f.applyPadding();
            assertEquals(50, f.input.getPaddingBottom());
            assertTrue(f.hasPaddingListener());

            // Simulate Gboard's inset rewrite during a candidate-collapse layout pass.
            f.input.setPadding(0, 0, 0, 100);
            f.input.layout(0, 0, 1000, 1050);
            assertEquals("Layout listener must rescale before the next decor pre-draw",
                    50, f.input.getPaddingBottom());

            ShadowLooper.idleMainLooper();
            assertEquals(50, f.input.getPaddingBottom());
            assertEquals(100, f.stockBottom());
        }
    }

    @Test public void fullPaddingRestoresStockAndDropsListener() throws Exception {
        try (Fixture f = new Fixture()) {
            f.setNavPaddingPercent(30);
            f.applyPadding();
            assertEquals(30, f.input.getPaddingBottom());
            assertTrue(f.hasPaddingListener());

            f.setNavPaddingPercent(100);
            f.applyPadding();
            assertEquals(100, f.input.getPaddingBottom());
            assertFalse(f.hasPaddingListener());
            assertTrue(f.paddingSnapshots().isEmpty());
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

        void applyPadding() throws Exception {
            invoke("applyInputBottomPadding",
                    new Class<?>[]{Window.class, View.class, stateClass},
                    window, root, state);
        }

        int stockBottom() throws Exception {
            InputPaddingSnapshotAccess access = snapshot();
            return access.stockBottom;
        }

        void setLastAppliedBottom(int value) throws Exception {
            InputPaddingSnapshotAccess access = snapshot();
            Field field = access.snap.getClass().getDeclaredField("lastAppliedBottom");
            field.setAccessible(true);
            field.setInt(access.snap, value);
        }

        boolean hasPaddingListener() throws Exception {
            Field watch = stateClass.getDeclaredField("inputPaddingWatch");
            watch.setAccessible(true);
            Field listener = stateClass.getDeclaredField("inputPaddingListener");
            listener.setAccessible(true);
            return watch.get(state) == input && listener.get(state) != null;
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
