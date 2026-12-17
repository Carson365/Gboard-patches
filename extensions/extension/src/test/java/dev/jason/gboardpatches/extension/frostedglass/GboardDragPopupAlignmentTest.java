package dev.jason.gboardpatches.extension.frostedglass;

import static org.junit.Assert.assertEquals;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;

import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public final class GboardDragPopupAlignmentTest {
    @After
    public void tearDown() {
        GboardDragPopupAlignmentRuntime.resetForTests();
    }

    @Test
    public void translatesImeRelativeRectToPopupWindowCoordinatesBeforeAndAfterLayout() {
        Context context = RuntimeEnvironment.getApplication();

        ScreenPositionedView candidate = new ScreenPositionedView(context, 108, 1620);
        candidate.attachForTest();
        candidate.layout(0, 0, 290, 108);

        FakeDragPopup popup = new FakeDragPopup(context, 0, 96);
        popup.spacer.setLayoutParams(new FrameLayout.LayoutParams(1080, 1530));
        popup.addView(popup.spacer);
        popup.addView(popup.trashIcon);
        popup.trashIcon.layout(490, 1180, 586, 1276);
        popup.layout(0, 0, 1080, 2400);

        GboardDragPopupAlignmentRuntime.beginShow(popup, candidate);

        // Before popup attachment, rect comes in relative to IME DecorView (say top = 1524);
        // adjustViewRect aligns it to screen coordinates (top = 1620).
        Rect candidateRect = new Rect(108, 1524, 398, 1632);
        Rect adjusted = GboardDragPopupAlignmentRuntime.adjustViewRect(candidate, candidateRect);
        assertEquals(new Rect(108, 1620, 398, 1728), adjusted);

        popup.highlight.setBounds(adjusted);
        popup.tracker.prepare(adjusted, new Rect(490, 1180, 586, 1276), 200f, 1650f);
        popup.card.setBounds(popup.tracker.currentBounds());

        // Now attach popup whose window top is at y=96 on screen -> expected top in popup = 1524.
        popup.attachForTest();
        GboardDragPopupAlignmentRuntime.afterPopupLayout(popup);

        assertEquals(new Rect(108, 1524, 398, 1632), popup.highlight.getBounds());
        assertEquals(1524, popup.spacer.getLayoutParams().height);
        assertEquals(1524, popup.card.getBounds().top);
    }

    @Test
    public void alignsUsingStatusBarInsetsAndRealignsOnPreDrawWhenPopupRelayoutChangesOrigin() {
        Context context = RuntimeEnvironment.getApplication();

        android.view.WindowInsets statusInsets = new android.view.WindowInsets.Builder()
                .setInsetsIgnoringVisibility(
                        android.view.WindowInsets.Type.statusBars(),
                        android.graphics.Insets.of(0, 199, 0, 0))
                .build();
        ScreenPositionedView candidate = new ScreenPositionedView(context, 108, 2013) {
            @Override
            public android.view.WindowInsets getRootWindowInsets() {
                return statusInsets;
            }
        };
        candidate.attachForTest();
        candidate.layout(0, 0, 290, 108);

        FakeDragPopup popup = new FakeDragPopup(context, 0, 199);
        popup.spacer.setLayoutParams(new FrameLayout.LayoutParams(1344, 1706));
        popup.addView(popup.spacer);
        popup.addView(popup.trashIcon);
        popup.trashIcon.layout(620, 1400, 724, 1504);
        popup.layout(0, 0, 1344, 2793);

        GboardDragPopupAlignmentRuntime.beginShow(popup, candidate);

        // Pre-attach estimate subtracts StatusBar top inset (199) from screen Y (2013) -> 1814.
        Rect preAttachRect = GboardDragPopupAlignmentRuntime.adjustViewRect(
                candidate, new Rect(108, 1706, 398, 1814));
        assertEquals(new Rect(108, 1814, 398, 1922), preAttachRect);

        // Simulate stale pre-relayout coordinates (top = 2013), then popup attaches at y = 199
        // and dispatches onPreDraw right before drawing.
        popup.highlight.setBounds(new Rect(108, 2013, 398, 2121));
        popup.spacer.getLayoutParams().height = 2013;
        popup.tracker.prepare(
                new Rect(108, 2013, 398, 2121),
                new Rect(620, 1400, 724, 1504),
                200f,
                2040f);
        popup.card.setBounds(popup.tracker.currentBounds());

        popup.setVisibility(View.VISIBLE);
        popup.attachForTest();
        popup.getViewTreeObserver().dispatchOnPreDraw();

        assertEquals(new Rect(108, 1814, 398, 1922), popup.highlight.getBounds());
        assertEquals(1814, popup.spacer.getLayoutParams().height);
        assertEquals(1814, popup.card.getBounds().top);
    }

    private static class ScreenPositionedView extends View {
        private final int screenX;
        private final int screenY;
        private boolean fakeAttached;

        ScreenPositionedView(Context context, int screenX, int screenY) {
            super(context);
            this.screenX = screenX;
            this.screenY = screenY;
        }

        void attachForTest() {
            this.fakeAttached = true;
        }

        @Override
        public boolean isAttachedToWindow() {
            return fakeAttached || super.isAttachedToWindow();
        }

        @Override
        public void getLocationOnScreen(int[] outLocation) {
            outLocation[0] = screenX;
            outLocation[1] = screenY;
        }
    }

    private static final class FakeDragPopup extends FrameLayout {
        private final int screenX;
        private final int screenY;
        private boolean fakeAttached;

        final View spacer;
        final ImageView trashIcon;
        final ColorDrawable highlight = new ColorDrawable();
        final Drawable card = new DummyDrawable();
        final FakeTracker tracker = new FakeTracker();

        FakeDragPopup(Context context, int screenX, int screenY) {
            super(context);
            this.screenX = screenX;
            this.screenY = screenY;
            this.spacer = new View(context);
            this.trashIcon = new ImageView(context);
        }

        void attachForTest() {
            this.fakeAttached = true;
        }

        @Override
        public boolean isAttachedToWindow() {
            return fakeAttached || super.isAttachedToWindow();
        }

        @Override
        public void getLocationOnScreen(int[] outLocation) {
            outLocation[0] = screenX;
            outLocation[1] = screenY;
        }
    }

    private static final class FakeTracker {
        public Rect source = new Rect();
        public float anchorX;
        public float anchorY;

        public void prepare(Rect src, Rect target, float x, float y) {
            this.source = new Rect(src);
            this.anchorX = x;
            this.anchorY = y;
        }

        public Rect currentBounds() {
            return new Rect(source);
        }
    }

    private static final class DummyDrawable extends Drawable {
        @Override
        public void draw(Canvas canvas) {
        }

        @Override
        public void setAlpha(int alpha) {
        }

        @Override
        public void setColorFilter(ColorFilter colorFilter) {
        }

        @Override
        public int getOpacity() {
            return PixelFormat.TRANSLUCENT;
        }
    }
}
