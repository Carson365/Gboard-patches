package dev.jason.gboardpatches.extension.hidecollapsechevron;

import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageButton;

import org.junit.Assert;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.lang.reflect.Method;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33)
public final class GboardHideCollapseChevronRuntimeTest {
    @Test
    public void hideViewUsesGoneWithoutRemovingFromParent() throws Exception {
        FrameLayout parent = new FrameLayout(RuntimeEnvironment.getApplication());
        ImageButton back = new ImageButton(RuntimeEnvironment.getApplication());
        ImageButton switcher = new ImageButton(RuntimeEnvironment.getApplication());
        parent.addView(back);
        parent.addView(switcher);

        Method hideView = GboardHideCollapseChevronRuntime.class.getDeclaredMethod(
                "hideView", View.class);
        hideView.setAccessible(true);
        hideView.invoke(null, back);

        Assert.assertEquals(View.GONE, back.getVisibility());
        Assert.assertEquals(View.VISIBLE, switcher.getVisibility());
        Assert.assertSame(parent, back.getParent());
        Assert.assertEquals(2, parent.getChildCount());
    }

    @Test
    public void hideBarModeHidesEntireFrame() throws Exception {
        FrameLayout frame = new FrameLayout(RuntimeEnvironment.getApplication());
        frame.addView(new View(RuntimeEnvironment.getApplication()));
        Method hideView = GboardHideCollapseChevronRuntime.class.getDeclaredMethod(
                "hideView", View.class);
        hideView.setAccessible(true);
        hideView.invoke(null, frame);
        Assert.assertEquals(View.GONE, frame.getVisibility());
        Assert.assertEquals(1, frame.getChildCount());
    }

    @Test
    public void hideBackModeMatchesInputMethodNavBackAndRestoreRevertsPatchHiddenViews()
            throws Exception {
        var context = RuntimeEnvironment.getApplication();
        int navBackId = context.getResources().getIdentifier(
                "input_method_nav_back", "id", "android");
        Assert.assertTrue("Expected framework input_method_nav_back id in Robolectric",
                navBackId != 0);

        FrameLayout frame = new FrameLayout(context);
        ImageButton back = new ImageButton(context);
        back.setId(navBackId);
        ImageButton switcher = new ImageButton(context);
        frame.addView(back);
        frame.addView(switcher);

        Method hideFrame = GboardHideCollapseChevronRuntime.class.getDeclaredMethod(
                "hideFrame", View.class, String.class);
        hideFrame.setAccessible(true);
        hideFrame.invoke(null, frame, GboardHideCollapseChevronSettings.MODE_HIDE_BACK);

        Assert.assertEquals(View.VISIBLE, frame.getVisibility());
        Assert.assertEquals(View.GONE, back.getVisibility());
        Assert.assertEquals(View.VISIBLE, switcher.getVisibility());

        Method restoreFrame = GboardHideCollapseChevronRuntime.class.getDeclaredMethod(
                "restoreFrame", View.class);
        restoreFrame.setAccessible(true);
        restoreFrame.invoke(null, frame);

        Assert.assertEquals(View.VISIBLE, frame.getVisibility());
        Assert.assertEquals(View.VISIBLE, back.getVisibility());
        Assert.assertEquals(View.VISIBLE, switcher.getVisibility());
    }

    @Test
    public void restoreFrameDoesNotUnhideFrameworkGoneBackButton() throws Exception {
        var context = RuntimeEnvironment.getApplication();
        int navBackId = context.getResources().getIdentifier(
                "input_method_nav_back", "id", "android");
        Assert.assertTrue(navBackId != 0);

        FrameLayout frame = new FrameLayout(context);
        ImageButton back = new ImageButton(context);
        back.setId(navBackId);
        back.setVisibility(View.GONE);
        frame.addView(back);

        Method hideFrame = GboardHideCollapseChevronRuntime.class.getDeclaredMethod(
                "hideFrame", View.class, String.class);
        hideFrame.setAccessible(true);
        hideFrame.invoke(null, frame, GboardHideCollapseChevronSettings.MODE_HIDE_BACK);

        Method restoreFrame = GboardHideCollapseChevronRuntime.class.getDeclaredMethod(
                "restoreFrame", View.class);
        restoreFrame.setAccessible(true);
        restoreFrame.invoke(null, frame);

        Assert.assertEquals(View.GONE, back.getVisibility());
    }
}
