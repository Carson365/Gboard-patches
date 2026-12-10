package dev.jason.gboardpatches.extension.frostedglass;

import android.os.Build;
import android.view.Window;

/** Thin lifecycle adapter; Gboard version bindings stay in the patch module. */
public final class GboardFrostedGlassLifecycleRuntime {
    private GboardFrostedGlassLifecycleRuntime() {}

    private static boolean supported() {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.S;
    }

    public static void afterConfigureWindow(Window window, boolean fullscreen, boolean candidatesOnly) {
        if (!supported()) return;
        try {
            GboardFrostedGlassRuntime.afterConfigureWindow(window, fullscreen, candidatesOnly);
        } catch (Throwable ignored) { /* Stock window configuration stays in effect. */ }
    }
    /**
     * After {@link android.inputmethodservice.InputMethodService#onComputeInsets}, clamp the
     * reported content/visible tops so apps never observe a stock-padding interim height.
     */
    public static void afterComputeInsets(Object service, Object insets) {
        if (!supported()) return;
        try {
            GboardFrostedGlassRuntime.afterComputeInsets(service, insets);
        } catch (Throwable ignored) { /* Stock insets stay in effect. */ }
    }

    /**
     * InputView.setPadding / setPaddingRelative entry: scale stock bottom padding before
     * {@code requestLayout} so measure never sees the tall interim (API 14+ Type.ime flash).
     */
    public static int filterInputViewBottomPadding(Object inputView, int bottom) {
        if (!supported()) return bottom;
        try {
            return GboardFrostedGlassRuntime.filterInputViewBottomPadding(inputView, bottom);
        } catch (Throwable ignored) {
            return bottom;
        }
    }
    public static void onInputViewStarted(Object receiver) {
        if (!supported()) return;
        try {
            GboardFrostedGlassRuntime.onWindowShown(receiver);
        } catch (Throwable ignored) { /* Never affect showing the IME. */ }
    }
    public static void onInputWindowHidden(Object receiver) {
        if (!supported()) return;
        try {
            GboardFrostedGlassRuntime.onWindowHidden(receiver);
        } catch (Throwable ignored) { /* Never affect hiding the IME. */ }
    }
    /** Entry of the 18.5.4 nav-bar styling method; returns the model to apply. */
    public static Object onApplyNavBarEntry(Window window, Object owner, Object params) {
        if (!supported()) return params;
        try {
            return GboardSeamlessNavBarRuntime.onApplyNavBarEntry(window, owner, params);
        } catch (Throwable ignored) {
            return params;
        }
    }
    /** Before each return of the nav-bar styling method. */
    public static void onApplyNavBarExit(Object params) {
        if (!supported()) return;
        try {
            GboardSeamlessNavBarRuntime.onApplyNavBarExit(params);
        } catch (Throwable ignored) { /* Stock navigation styling stays in effect. */ }
    }
}
