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
        if (!settingsEnabled(context)) {
            return;
        }
        View decor = decorViewOrNull(service);
        if (!(decor instanceof ViewGroup decorGroup)) {
            return;
        }
        ensureHierarchyListener(decorGroup);
        View frame = findNavigationBarFrame(decorGroup);
        if (frame != null) {
            hideFrame(frame, settingsMode(context));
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

    private static void ensureHierarchyListener(ViewGroup decor) {
        Object existing = decor.getTag(LISTENER_TAG);
        if (existing instanceof ViewGroup.OnHierarchyChangeListener) {
            return;
        }
        ViewGroup.OnHierarchyChangeListener listener = new ViewGroup.OnHierarchyChangeListener() {
            @Override
            public void onChildViewAdded(View parent, View child) {
                reapplyFromDecor(decor);
            }

            @Override
            public void onChildViewRemoved(View parent, View child) {
                // No-op: hide is reapplied when the framework re-adds the frame.
            }
        };
        decor.setOnHierarchyChangeListener(listener);
        decor.setTag(LISTENER_TAG, listener);
    }

    private static void reapplyFromDecor(ViewGroup decor) {
        Context context = decor.getContext();
        if (context == null || !settingsEnabled(context)) {
            return;
        }
        View frame = findNavigationBarFrame(decor);
        if (frame != null) {
            hideFrame(frame, settingsMode(context));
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
            // Option A: hide the collapse/back control only; leave ime_switcher alone.
            View back = findBackChild(frame);
            if (back != null) {
                hideView(back);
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
                (view, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
                    Context context = view.getContext();
                    if (context == null || !settingsEnabled(context)) {
                        return;
                    }
                    hideFrame(view, settingsMode(context));
                };
        frame.addOnLayoutChangeListener(listener);
        frame.setTag(LISTENER_TAG, listener);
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
            return "back".equals(entry);
        } catch (Resources.NotFoundException ignored) {
            return false;
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private static void hideView(View view) {
        try {
            if (view.getVisibility() != View.GONE) {
                view.setVisibility(View.GONE);
            }
            // Framework inset listeners may force VISIBLE; neutralize hit-testing as a fallback.
            if (view.getVisibility() != View.GONE) {
                view.setAlpha(0f);
                view.setClickable(false);
                view.setEnabled(false);
                view.setFocusable(false);
                view.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            }
        } catch (Throwable ignored) {
            // Never affect IME docking or touch for the rest of the keyboard.
        }
    }
}
