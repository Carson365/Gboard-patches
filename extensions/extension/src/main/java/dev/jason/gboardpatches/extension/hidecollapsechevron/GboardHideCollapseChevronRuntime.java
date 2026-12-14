package dev.jason.gboardpatches.extension.hidecollapsechevron;

import android.app.Dialog;
import android.content.Context;
import android.content.res.Resources;
import android.inputmethodservice.InputMethodService;
import android.os.Build;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;

import java.lang.ref.WeakReference;

/**
 * Hides Gboard's framework-rendered IME collapse chevron (Option A) or the full
 * {@code NavigationBarFrame} (Option B). Never removes the frame from the DecorView
 * (framework re-inflates when the field is null), never pins InputView height, and
 * never rewrites bottom padding/insets used by Frosted Glass.
 */
public final class GboardHideCollapseChevronRuntime {
    private static final String NAVIGATION_BAR_FRAME =
            "android.inputmethodservice.navigationbar.NavigationBarFrame";
    private static final int LISTENER_TAG =
            0x6a736f6e /* "json" */;
    private static final int HIDDEN_BY_PATCH_TAG =
            0x6a736f6f /* "jsoo" */;
    private static final long SETTINGS_CACHE_MS = 500L;
    private static final ThreadLocal<Boolean> APPLYING = ThreadLocal.withInitial(() -> false);

    private static long lastSettingsReadMs = -SETTINGS_CACHE_MS;
    private static boolean cachedEnabled = GboardHideCollapseChevronSettings.DEFAULT_ENABLED;
    private static String cachedMode = GboardHideCollapseChevronSettings.DEFAULT_MODE;

    private GboardHideCollapseChevronRuntime() {
    }

    public static void onWindowShown(Object receiver) {
        apply(receiver);
    }

    public static void onInputViewStarted(Object receiver) {
        apply(receiver);
    }

    private static void apply(Object receiver) {
        if (!(receiver instanceof InputMethodService service)) {
            return;
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            return;
        }
        Context context = service;
        View decor = decorViewOrNull(service);
        if (!(decor instanceof ViewGroup decorGroup)) {
            return;
        }
        boolean enabled = settingsEnabled(context);
        if (enabled) {
            ensureDecorLayoutListener(decorGroup);
        }
        View frame = findNavigationBarFrame(decorGroup);
        if (frame != null) {
            applyOrRestoreFrame(frame, context);
        }
    }

    private static void applyOrRestoreFrame(View frame, Context context) {
        if (context == null) {
            return;
        }
        if (settingsEnabled(context)) {
            hideFrame(frame, settingsMode(context));
        } else {
            restoreFrame(frame);
        }
    }

    private static boolean settingsEnabled(Context context) {
        long now = SystemClock.uptimeMillis();
        if (now - lastSettingsReadMs < SETTINGS_CACHE_MS) {
            return cachedEnabled;
        }
        lastSettingsReadMs = now;
        try {
            cachedEnabled = GboardHideCollapseChevronSettings.readEnabled(context);
            cachedMode = GboardHideCollapseChevronSettings.readMode(context);
        } catch (Throwable ignored) {
            cachedEnabled = GboardHideCollapseChevronSettings.DEFAULT_ENABLED;
            cachedMode = GboardHideCollapseChevronSettings.DEFAULT_MODE;
        }
        return cachedEnabled;
    }

    private static String settingsMode(Context context) {
        settingsEnabled(context);
        return cachedMode;
    }

    private static View decorViewOrNull(InputMethodService service) {
        try {
            // InputMethodService.getWindow() returns the soft-input Dialog, whose Window
            // owns the DecorView that hosts NavigationBarFrame.
            Dialog softInputDialog = service.getWindow();
            if (softInputDialog == null) {
                return null;
            }
            Window window = softInputDialog.getWindow();
            if (window == null) {
                return null;
            }
            return window.getDecorView();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void ensureDecorLayoutListener(ViewGroup decor) {
        Object existing = decor.getTag(LISTENER_TAG);
        if (existing instanceof View.OnLayoutChangeListener) {
            return;
        }
        // Additive listener: never clobbers any existing OnHierarchyChangeListener on DecorView.
        View.OnLayoutChangeListener listener =
                (view, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
                    if (view instanceof ViewGroup group) {
                        reapplyFromDecor(group);
                    }
                };
        decor.addOnLayoutChangeListener(listener);
        decor.setTag(LISTENER_TAG, listener);
    }

    private static void reapplyFromDecor(ViewGroup decor) {
        View frame = findNavigationBarFrame(decor);
        if (frame != null) {
            applyOrRestoreFrame(frame, decor.getContext());
        }
    }

    private static View findNavigationBarFrame(ViewGroup root) {
        for (int index = 0; index < root.getChildCount(); index++) {
            View child = root.getChildAt(index);
            if (child == null) {
                continue;
            }
            if (NAVIGATION_BAR_FRAME.equals(child.getClass().getName())) {
                return child;
            }
            if (child instanceof ViewGroup group) {
                View nested = findNavigationBarFrame(group);
                if (nested != null) {
                    return nested;
                }
            }
        }
        return null;
    }

    private static void hideFrame(View frame, String mode) {
        if (Boolean.TRUE.equals(APPLYING.get())) {
            return;
        }
        APPLYING.set(true);
        try {
            ensureLayoutListener(frame);
            if (GboardHideCollapseChevronSettings.isHideBarMode(mode)) {
                hideView(frame);
                return;
            }
            // Option A: hide the collapse/back control only; leave ime_switcher (and frame) visible.
            restoreViewIfHiddenByPatch(frame);
            View back = findBackChild(frame);
            if (back != null) {
                ensureBackLayoutListener(back, frame);
                hideView(back);
            }
        } finally {
            APPLYING.set(false);
        }
    }

    private static void restoreFrame(View frame) {
        if (Boolean.TRUE.equals(APPLYING.get())) {
            return;
        }
        APPLYING.set(true);
        try {
            restoreViewIfHiddenByPatch(frame);
            View back = findBackChild(frame);
            if (back != null) {
                restoreViewIfHiddenByPatch(back);
            }
        } finally {
            APPLYING.set(false);
        }
    }

    private static void ensureLayoutListener(View frame) {
        Object existing = frame.getTag(LISTENER_TAG);
        if (existing instanceof View.OnLayoutChangeListener) {
            return;
        }
        View.OnLayoutChangeListener listener =
                (view, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) ->
                        applyOrRestoreFrame(view, view.getContext());
        frame.addOnLayoutChangeListener(listener);
        frame.setTag(LISTENER_TAG, listener);
    }

    private static void ensureBackLayoutListener(View back, View frame) {
        Object existing = back.getTag(LISTENER_TAG);
        if (existing instanceof View.OnLayoutChangeListener) {
            return;
        }
        WeakReference<View> frameRef = new WeakReference<>(frame);
        View.OnLayoutChangeListener listener =
                (view, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
                    View targetFrame = frameRef.get();
                    if (targetFrame != null) {
                        applyOrRestoreFrame(targetFrame, targetFrame.getContext());
                    }
                };
        back.addOnLayoutChangeListener(listener);
        back.setTag(LISTENER_TAG, listener);
    }

    private static View findBackChild(View root) {
        if (isBackControl(root)) {
            return root;
        }
        if (!(root instanceof ViewGroup group)) {
            return null;
        }
        for (int index = 0; index < group.getChildCount(); index++) {
            View child = group.getChildAt(index);
            if (child == null) {
                continue;
            }
            View match = findBackChild(child);
            if (match != null) {
                return match;
            }
        }
        return null;
    }

    private static boolean isBackControl(View view) {
        int id = view.getId();
        if (id == View.NO_ID) {
            return false;
        }
        try {
            Resources resources = view.getResources();
            if (resources == null) {
                return false;
            }
            String entry = resources.getResourceEntryName(id);
            return "input_method_nav_back".equals(entry) || "back".equals(entry);
        } catch (Resources.NotFoundException ignored) {
            return false;
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private static void hideView(View view) {
        try {
            boolean wasVisibleOrPatched = view.getVisibility() != View.GONE
                    || Boolean.TRUE.equals(view.getTag(HIDDEN_BY_PATCH_TAG));
            if (!wasVisibleOrPatched) {
                return;
            }
            view.setTag(HIDDEN_BY_PATCH_TAG, Boolean.TRUE);
            if (view.getVisibility() != View.GONE) {
                view.setVisibility(View.GONE);
            }
            // Keep alpha=0f as well so mid-frame ButtonDispatcher visibility resets cannot flash.
            if (view.getAlpha() != 0f) {
                view.setAlpha(0f);
            }
            // Framework inset listeners may force VISIBLE; neutralize hit-testing as a fallback.
            if (view.getVisibility() != View.GONE) {
                view.setClickable(false);
                view.setEnabled(false);
                view.setFocusable(false);
                view.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            }
        } catch (Throwable ignored) {
            // Never affect IME docking or touch for the rest of the keyboard.
        }
    }

    private static void restoreViewIfHiddenByPatch(View view) {
        try {
            if (!Boolean.TRUE.equals(view.getTag(HIDDEN_BY_PATCH_TAG))) {
                return;
            }
            view.setTag(HIDDEN_BY_PATCH_TAG, null);
            if (view.getVisibility() == View.GONE) {
                view.setVisibility(View.VISIBLE);
            }
            if (view.getAlpha() == 0f) {
                view.setAlpha(1f);
            }
            view.setClickable(true);
            view.setEnabled(true);
            view.setFocusable(true);
            view.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_AUTO);
        } catch (Throwable ignored) {
            // Never affect IME docking or touch for the rest of the keyboard.
        }
    }
}
