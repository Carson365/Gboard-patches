package dev.jason.gboardpatches.extension.frostedglass;

import android.app.Dialog;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Path;
import android.graphics.Canvas;
import android.graphics.Outline;
import android.graphics.PixelFormat;
import android.graphics.PorterDuff;
import android.graphics.Rect;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.DrawableWrapper;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.inputmethodservice.InputMethodService;
import android.os.Build;
import android.os.PowerManager;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.View;
import android.view.ViewTreeObserver;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.util.Log;
import android.util.DisplayMetrics;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.IdentityHashMap;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.ref.WeakReference;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.lsposed.hiddenapibypass.HiddenApiBypass;
import androidx.annotation.RequiresApi;

import dev.jason.gboardpatches.extension.flagsettings.GboardFlagRuntimeContext;

/** Android public-API runtime for a bounded IME background blur. */
@RequiresApi(Build.VERSION_CODES.S)
public final class GboardFrostedGlassRuntime {
    private static final String TAG = "GboardPatchesBlur";
    private static final String KEYBOARD_ROOT_TAG = ".keyboard-base-area.keyboard-outline";
    // Floating mode uses the same semantic root without the docked outline suffix.
    private static final String FLOATING_KEYBOARD_ROOT_TAG = ".keyboard-base-area";
    // A decor layout callback fires for every layout pass (e.g. each candidate update),
    // not only for geometry changes. Settings are refreshed on show/configure and at most
    // this often from layout, so a change made while the keyboard stays open still lands.
    private static final long SETTINGS_REFRESH_MS = 2000L;
    private static final long FIRST_FALLBACK_MS = 48L;
    private static final long SECOND_FALLBACK_MS = 144L;
    // Since Android 11 the IME gets onWindowHidden when its hide animation starts, so the
    // window keeps drawing while it slides out. Keep the glass until that animation ends.
    private static final long HIDE_RESTORE_MS = 500L;
    private static final int TARGET_SURFACE = 1;
    private static final int TARGET_KEY = 2;
    private static final int TARGET_ACTION_KEY = 4;
    private static final int TARGET_CANDIDATES_TEXT = 8;
    private static final int CANDIDATE_TEXT_LIGHT_COLOR = 0xFFF0F2F5;
    // Gboard paints its own strip in InputView from this SDK; below it the strip is the
    // system-drawn Window navigation color (ewx.ak and rra.f share this gate).
    private static final int STOCK_STRIP_SDK = 36;
    // Refuse to lock the IME window (or clamp insets) below this — an early
    // pre-layout lock crushed the keyboard on u32.16.
    private static final int MIN_LOCKABLE_IME_HEIGHT_PX = 120;
    private static final int OPAQUE = 255;
    private static final Map<Window, State> STATES = new WeakHashMap<>();
    private static final Map<Window, Boolean> CONFIGURED_EXCLUSIONS = new WeakHashMap<>();
    // Fallback when setPadding runs before a Window State exists (early inflate).
    private static final Map<View, InputPaddingSnapshot> PADDING_WRITE_SNAPSHOTS =
            new WeakHashMap<>();
    // InputView → IME Window once apply/filter has resolved it (Robolectric / early inflate).
    private static final Map<View, Window> PADDING_VIEWS = new WeakHashMap<>();
    // Bypasses filterInputViewBottomPadding when restoreInputPaddings writes snap.stockBottom.
    private static final ThreadLocal<Boolean> RESTORING_INPUT_PADDING =
            ThreadLocal.withInitial(() -> Boolean.FALSE);
    private static final AtomicBoolean HIDDEN_API_READY = new AtomicBoolean();
    private static volatile WeakReference<InputMethodService> activeService =
            new WeakReference<>(null);
    // A failed draw ends that keyboard session. Only a backend that keeps failing is abandoned
    // for the rest of this process, so one transient failure cannot end the glass for good.
    private static final int MAX_BLUR_DRAW_FAILURES = 3;
    private static final AtomicInteger BLUR_DRAW_FAILURES = new AtomicInteger();

    private GboardFrostedGlassRuntime() {
    }

    public static void onConfigureWindow(Object receiver, boolean fullscreen,
            boolean candidatesOnly) {
        try {
            if (!(receiver instanceof InputMethodService service)) {
                return;
            }
            activeService = new WeakReference<>(service);
            if (!isUserUnlocked(service)) {
                return;
            }
            Window window = windowOf(service);
            if (window == null) {
                return;
            }
            synchronized (STATES) {
                CONFIGURED_EXCLUSIONS.put(window, fullscreen || candidatesOnly);
            }
            boolean frostedEnabled = GboardFrostedGlassSettingsRuntime.isEnabled();
            int navPaddingPercent = GboardFrostedGlassSettingsRuntime.navPaddingPercent();
            if ((!frostedEnabled && navPaddingPercent >= 100)
                    || fullscreen || candidatesOnly) {
                disable(window);
                return;
            }
            ensureHiddenApiAccess();
            if (frostedEnabled && canUseBackgroundBlur(service)) scheduleApply(window, service);
            else prepareBeforeDraw(window, service);
        } catch (Throwable ignored) {
            // Lifecycle entry points must fail closed and never crash the IME.
        }
    }

    public static void afterConfigureWindow(Window window, boolean fullscreen,
            boolean candidatesOnly) {
        try {
            if (window == null) {
                return;
            }
            InputMethodService service = activeService.get();
            Context context = service != null ? service : contextOf(window);
            if (!isUserUnlocked(context)) {
                return;
            }
            synchronized (STATES) {
                CONFIGURED_EXCLUSIONS.put(window, fullscreen || candidatesOnly);
            }
            if (fullscreen || candidatesOnly || context == null) {
                disable(window);
                return;
            }
            boolean frostedEnabled = GboardFrostedGlassSettingsRuntime.isEnabled();
            int navPaddingPercent = GboardFrostedGlassSettingsRuntime.navPaddingPercent();
            if (!frostedEnabled && navPaddingPercent >= 100) {
                disable(window);
                return;
            }
            ensureHiddenApiAccess();
            if (frostedEnabled && canUseBackgroundBlur(context)) scheduleApply(window, context);
            else prepareBeforeDraw(window, context);
        } catch (Throwable ignored) {
            // Lifecycle entry points must fail closed and never crash the IME.
        }
    }

    public static void onWindowShown(Object receiver) {
        try {
            if (!(receiver instanceof InputMethodService service)) {
                return;
            }
            activeService = new WeakReference<>(service);
            if (!isUserUnlocked(service)) {
                return;
            }
            Window window = windowOf(service);
            if (window == null) {
                return;
            }
            if (isSurfaceExcluded(window, service)) {
                disable(window);
                return;
            }
            boolean frostedEnabled = GboardFrostedGlassSettingsRuntime.isEnabled();
            int navPaddingPercent = GboardFrostedGlassSettingsRuntime.navPaddingPercent();
            if (!frostedEnabled && navPaddingPercent >= 100) {
                disable(window);
                return;
            }
            ensureHiddenApiAccess();
            if (frostedEnabled && canUseBackgroundBlur(service)) scheduleApply(window, service);
            else prepareBeforeDraw(window, service);
        } catch (Throwable ignored) {
            // Lifecycle entry points must fail closed and never crash the IME.
        }
    }

    public static void onWindowHidden(Object receiver) {
        try {
            if (!(receiver instanceof InputMethodService service)) {
                activeService = new WeakReference<>(null);
                return;
            }
            if (!isUserUnlocked(service)) {
                activeService = new WeakReference<>(null);
                return;
            }
            Window window = windowOf(service);
            if (window != null) {
                hideAfterAnimation(window);
            }
            activeService = new WeakReference<>(null);
        } catch (Throwable ignored) {
            activeService = new WeakReference<>(null);
        }
    }

    /**
     * Stops all per-frame work at once, but restores the stock theme only after the hide
     * animation; restoring now would flash the opaque theme while the keyboard slides out.
     */
    private static void hideAfterAnimation(Window window) {
        State state;
        synchronized (STATES) {
            state = STATES.get(window);
        }
        View decor = window.getDecorView();
        long delay = hideRestoreDelayMs();
        if (state == null || decor == null || delay <= 0L) {
            disable(window);
            return;
        }
        ++state.layoutGeneration;
        state.hiding = true;
        if (state.blurCommitRedraw != null) {
            state.blurCommitPending = true;
        }
        cleanupStep(() -> stopGpuKeepAlive(state));
        cleanupStep(() -> cancelBlurCommitRedraw(state));
        cleanupStep(() -> cancelFallback(state));
        cleanupStep(() -> detachObservers(state));
        cancelHideRestore(state);
        Runnable restore = () -> cleanupStep(() -> {
            state.hideRestore = null;
            if (state.hiding && isCurrent(window, state)) disable(window);
        });
        state.hideRestore = restore;
        state.hideRestoreHost = decor;
        decor.postDelayed(restore, delay);
    }

    private static long hideRestoreDelayMs() {
        float scale = 1f;
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                scale = android.animation.ValueAnimator.getDurationScale();
            }
        } catch (Throwable ignored) {
            // Use the unscaled duration.
        }
        return scale <= 0f ? 0L : Math.round(HIDE_RESTORE_MS * scale);
    }

    private static void cancelHideRestore(State state) {
        if (state.hideRestore != null && state.hideRestoreHost != null) {
            state.hideRestoreHost.removeCallbacks(state.hideRestore);
        }
        state.hideRestore = null;
    }

    /** A show during the hide animation keeps the existing glass; no restore/reapply flash. */
    private static void resumeFromHide(State state) {
        if (!state.hiding) return;
        cancelHideRestore(state);
        state.hiding = false;
        state.structureDirty = true;
    }

    private static void detachObservers(State state) {
        if (state.preDrawTree != null && state.preDrawTree.isAlive())
            state.preDrawTree.removeOnPreDrawListener(state.preDrawObserver);
        if (state.observedDecor != null && state.preDrawObserver != null) {
            ViewTreeObserver currentTree = state.observedDecor.getViewTreeObserver();
            if (currentTree.isAlive()) currentTree.removeOnPreDrawListener(state.preDrawObserver);
        }
        if (state.decorLayoutObserverInstalled && state.observedDecor != null)
            state.observedDecor.removeOnLayoutChangeListener(state.decorLayoutObserver);
        if (state.containerLayoutListener != null && !state.observedContainers.isEmpty()) {
            for (ViewGroup container : state.observedContainers.keySet()) {
                cleanupStep(() -> container.removeOnLayoutChangeListener(state.containerLayoutListener));
            }
        }
        state.observedContainers.clear();
        state.paddingRelayoutPending = false;
        state.paddingRelayoutDepth = 0;
        state.lockedImeHeight = -1;
        state.lockedContentHeight = -1;
        state.lockedAppImeCoverage = -1;
        state.imeLayoutSettled = false;
        state.preDrawTree = null;
        state.preDrawObserver = null;
        state.decorLayoutObserverInstalled = false;
        state.decorLayoutObserver = null;
    }

    static boolean isUserUnlocked(Context context) {
        return GboardFlagRuntimeContext.isUserUnlocked(context);
    }

    private static void reapplyAfterLayout(Window window, Context context,
            State state, long layoutGeneration) {
        if (!isCurrent(window, state) || state.layoutGeneration != layoutGeneration
                || !isUserUnlocked(context)) {
            return;
        }
        try {
            verifyAndApply(window, context, state);
        } catch (Throwable ignored) {
            // Delayed theme reapplication must remain fail closed.
        }
    }

    /** One coalesced fallback per state, only while the keyboard is not prepared yet. */
    private static void scheduleFallback(View host, Window window, Context context,
            State state, long generation) {
        cancelFallback(state);
        Runnable second = () -> cleanupStep(() -> {
            state.fallback = null;
            if (!state.ready) reapplyAfterLayout(window, context, state, generation);
        });
        Runnable first = () -> cleanupStep(() -> {
            state.fallback = null;
            if (state.ready) return;
            reapplyAfterLayout(window, context, state, generation);
            if (!state.ready && isCurrent(window, state) && state.layoutGeneration == generation) {
                state.fallback = second;
                host.postDelayed(second, SECOND_FALLBACK_MS - FIRST_FALLBACK_MS);
            }
        });
        state.fallback = first;
        state.fallbackHost = host;
        host.postDelayed(first, FIRST_FALLBACK_MS);
    }

    private static void cancelFallback(State state) {
        if (state.fallback != null && state.fallbackHost != null) {
            state.fallbackHost.removeCallbacks(state.fallback);
        }
        state.fallback = null;
    }

    /**
     * A BackgroundBlurDrawable created during dispatchOnPreDraw registers the framework's
     * blur pre-draw listener into a copy-on-write list after the current snapshot has started,
     * and its first RenderNode position arrives after that draw. Schedule one next-frame redraw
     * so the framework listener runs and commits the blur region even if the keyboard stays idle.
     */
    private static void scheduleBlurCommitRedraw(Window window, View decor, State state) {
        cancelBlurCommitRedraw(state);
        if (decor == null || !isCurrent(window, state) || state.hiding) return;
        Runnable[] slot = new Runnable[1];
        Runnable redraw = () -> cleanupStep(() -> {
            if (state.blurCommitRedraw != slot[0]) return;
            state.blurCommitRedraw = null;
            state.blurCommitRedrawHost = null;
            if (!isCurrent(window, state) || state.hiding) return;
            View blurView = state.localBlurView;
            if (blurView != null && blurView.isAttachedToWindow()) {
                blurView.invalidate();
            }
            View navInput = state.navigation.input;
            if (navInput != null && navInput.isAttachedToWindow()) {
                navInput.invalidate();
            }
            if (decor.isAttachedToWindow()) {
                decor.invalidate();
            }
        });
        slot[0] = redraw;
        state.blurCommitRedraw = redraw;
        state.blurCommitRedrawHost = decor;
        try {
            decor.postOnAnimation(redraw);
        } catch (Throwable ignored) {
            state.blurCommitRedraw = null;
            state.blurCommitRedrawHost = null;
        }
    }

    private static void cancelBlurCommitRedraw(State state) {
        Runnable pending = state.blurCommitRedraw;
        View host = state.blurCommitRedrawHost;
        state.blurCommitRedraw = null;
        state.blurCommitRedrawHost = null;
        if (pending != null && host != null) {
            cleanupStep(() -> host.removeCallbacks(pending));
        }
    }

    private static void installDecorLayoutObserver(Window window,
            Context context, View decor, State state) {
        installPreDrawObserver(window, context, decor, state);
        if (state.decorLayoutObserverInstalled) {
            return;
        }
        View.OnLayoutChangeListener listener = (view, left, top, right, bottom,
                oldLeft, oldTop, oldRight, oldBottom) -> {
            try {
                if (!isCurrent(window, state) || state.hiding || !isUserUnlocked(context)) {
                    return;
                }
                // Android 14+ reports Type.ime() from the IME window frame, not
                // contentTopInsets. If WRAP_CONTENT leaked past configure reassert, put the
                // locked pixel height back — but ONLY when LayoutParams.height is wrong.
                // u32.18 keyed off decorHeight > coverage and fought WRAP_CONTENT every
                // layout (oscillation / disappear). Attrs mismatch is a one-shot repair.
                reassertLockedImeHeightIfAttrsDrifted(window, state);
                long generation = ++state.layoutGeneration;
                // Any view added or shown is laid out before it can draw, so this is the
                // structure signal. The pre-draw of this same traversal applies the result.
                state.structureDirty = true;
                if (SystemClock.uptimeMillis() - state.settingsLoadedAt >= SETTINGS_REFRESH_MS) {
                    state.settingsLoaded = false;
                }
                // An observer obtained before attach dies when merged; keep pre-draw alive.
                if (state.preDrawTree != view.getViewTreeObserver()) {
                    installPreDrawObserver(window, context, view, state);
                }
                if (!state.ready) scheduleFallback(view, window, context, state, generation);
            } catch (Throwable ignored) {
                // OEM/old-platform observer failures must not escape a layout traversal.
                cleanupStep(() -> disable(window));
            }
        };
        decor.addOnLayoutChangeListener(listener);
        state.observedDecor = decor;
        state.decorLayoutObserverInstalled = true;
        state.decorLayoutObserver = listener;
    }

    private static boolean isSurfaceExcluded(Window window, Context context) {
        synchronized (STATES) {
            return Boolean.TRUE.equals(CONFIGURED_EXCLUSIONS.get(window)) || (context instanceof InputMethodService service && service.isFullscreenMode());
        }
    }

    private static void installPreDrawObserver(Window window, Context context,
            View decor, State state) {
        ViewTreeObserver tree = decor.getViewTreeObserver();
        if (state.preDrawTree == tree) return;
        if (state.preDrawTree != null && state.preDrawTree.isAlive()) {
            state.preDrawTree.removeOnPreDrawListener(state.preDrawObserver);
        }
        // An observer obtained before attach is merged into the attached tree and dies.
        // Remove its transferred listener before registering on that new tree.
        if (state.preDrawObserver != null) tree.removeOnPreDrawListener(state.preDrawObserver);
        ViewTreeObserver.OnPreDrawListener listener = () -> {
            try {
                // The single per-frame unlock query; a locked frame skips without disposing.
                if (isCurrent(window, state) && !state.hiding && isUserUnlocked(context)) {
                    state.lastUiActivityAt = SystemClock.uptimeMillis();
                    state.gpuIdlePaused = false;
                    applyUnlocked(window, context, state);
                    // Scaling InputView padding after layout would draw one frame at stock
                    // height (the jump). Cancel this draw once so measure/layout adopt the
                    // scaled inset before pixels — without mid-layout setPadding that fights
                    // Gboard's configure/inset rewrite and leaves the IME stuck wrong longer.
                    if (state.paddingRelayoutPending) {
                        state.paddingRelayoutPending = false;
                        if (state.paddingRelayoutDepth < 2) {
                            state.paddingRelayoutDepth++;
                            return false;
                        }
                    }
                    state.paddingRelayoutDepth = 0;
                    // Pin frame heights after a stable scaled layout. App-facing IME height is
                    // clamped in afterComputeInsets; this keeps the keyboard geometry matched.
                    reconcileLockedImeHeight(window, state);
                    if (state.paddingRelayoutPending) {
                        state.paddingRelayoutPending = false;
                        if (state.paddingRelayoutDepth < 2) {
                            state.paddingRelayoutDepth++;
                            return false;
                        }
                        state.paddingRelayoutDepth = 0;
                    }
                    if (state.blurCommitPending && isCurrent(window, state) && !state.hiding) {
                        state.blurCommitPending = false;
                        scheduleBlurCommitRedraw(window, decor, state);
                    }
                }
            } catch (Throwable ignored) {
                cleanupStep(() -> disable(window));
            }
            // Never delay showing a keyboard while waiting for an OEM compositor.
            return true;
        };
        tree.addOnPreDrawListener(listener);
        state.preDrawTree = tree;
        state.preDrawObserver = listener;
    }

    private static boolean canUseBackgroundBlur(Context context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || context == null) {
            return false;
        }
        try {
            WindowManager manager = context.getSystemService(WindowManager.class);
            return manager != null && manager.isCrossWindowBlurEnabled();
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void scheduleApply(Window window, Context context) {
        try {
            State state = stateFor(window);
            window.clearFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND);
            View decor = window.getDecorView();
            if (decor == null) {
                disable(window);
                return;
            }
            if (isFloatingKeyboardActive(decor)) {
                state.floatingActive = true;
                unlockImeHeight(window, state);
                constrainKeyboardSurface(decor, state);
                prepareBeforeDraw(window, context);
                return;
            }
            // Prefer the locked scaled IME height when bottom padding is reduced. Forcing
            // WRAP_CONTENT here lets a stock-padding rewrite grow the frame and jump apps
            // before pre-draw can correct padding.
            int lockedHeight = state.lockedImeHeight >= MIN_LOCKABLE_IME_HEIGHT_PX
                    ? state.lockedImeHeight
                    : state.lockedAppImeCoverage;
            if (lockedHeight >= MIN_LOCKABLE_IME_HEIGHT_PX && state.navPaddingPercent < 100) {
                window.setLayout(WindowManager.LayoutParams.MATCH_PARENT, lockedHeight);
            } else {
                window.setLayout(WindowManager.LayoutParams.MATCH_PARENT,
                        WindowManager.LayoutParams.WRAP_CONTENT);
            }
            window.setGravity(Gravity.BOTTOM);
            constrainKeyboardSurface(decor, state);
            prepareBeforeDraw(window, context);
        } catch (Throwable ignored) {
            disable(window);
        }
    }

    private static void prepareBeforeDraw(Window window, Context context) {
        View decor = window.getDecorView();
        if (decor == null) return;
        State state = stateFor(window);
        resumeFromHide(state);
        state.settingsLoaded = false;
        state.structureDirty = true;
        state.lastUiActivityAt = SystemClock.uptimeMillis();
        state.gpuIdlePaused = false;
        // Gboard's onConfigureWindow setLayout(WRAP_CONTENT) runs just before our hook and
        // would unlock the IME frame. Re-assert the last stable scaled height immediately so
        // a mid-configure stock-padding rewrite cannot publish a taller inset to apps.
        if (isFloatingKeyboardActive(decor)) {
            state.floatingActive = true;
            unlockImeHeight(window, state);
        } else {
            reassertLockedImeHeight(window, state);
        }
        installDecorLayoutObserver(window, context, decor, state);
        verifyAndApply(window, context, state);
    }

    private static void verifyAndApply(Window window, Context context, State state) {
        if (!isCurrent(window, state)) return;
        if (!isUserUnlocked(context)) {
            disable(window);
            return;
        }
        applyUnlocked(window, context, state);
    }

    /** Caller has just checked {@link #isUserUnlocked}; this avoids a second query per frame. */
    private static void applyUnlocked(Window window, Context context, State state) {
        try {
            if (!isCurrent(window, state) || state.hiding) return;
            if (isSurfaceExcluded(window, context)) {
                disable(window);
                return;
            }
            // A draw callback never reloads CE/remote preferences. Show/configure and a
            // throttled layout refresh invalidate this snapshot; an unavailable setting
            // disables only this session.
            if (!state.settingsLoaded) {
                boolean frostedEnabled = GboardFrostedGlassSettingsRuntime.isEnabled();
                int navPaddingPercent = GboardFrostedGlassSettingsRuntime.navPaddingPercent();
                if (!frostedEnabled && navPaddingPercent >= 100) {
                    disable(window);
                    return;
                }
                state.frostedEnabled = frostedEnabled;
                state.radiusPx = GboardFrostedGlassSettingsRuntime.blurRadiusPx();
                state.customOpacity = GboardFrostedGlassSettingsRuntime.customOpacityPercent();
                state.customKeyOpacity = GboardFrostedGlassSettingsRuntime.customKeyOpacity();
                state.navigationEnabled = GboardFrostedGlassSettingsRuntime.isSeamlessNavBarEnabled();
                state.navPaddingPercent = navPaddingPercent;
                state.gpuKeepAlive = GboardFrostedGlassSettingsRuntime.isGpuKeepAliveEnabled();
                state.gpuKeepAliveFps = GboardFrostedGlassSettingsRuntime.gpuKeepAliveFps();
                state.gpuKeepAliveIdleCutback =
                        GboardFrostedGlassSettingsRuntime.isGpuKeepAliveIdleCutbackEnabled();
                state.settingsLoaded = true;
                state.settingsLoadedAt = SystemClock.uptimeMillis();
            }
            state.ready = false;
            ++state.pass;
            View decor = window.getDecorView();
            // The first window layout can precede InputView inflation. Keep the observer
            // alive until the semantic root arrives instead of disposing this session.
            View root = resolveKeyboardRoot(decor, state);
            if (root == null || !root.isAttachedToWindow()) return;
            if (!isDockedKeyboardRoot(root)) {
                state.floatingActive = true;
                restoreInputPaddings(window, state);
            } else {
                if (state.floatingActive) {
                    state.floatingActive = false;
                    unlockImeHeight(window, state);
                }
                applyInputBottomPadding(window, root, state);
            }
            if (!state.frostedEnabled) {
                stopGpuKeepAlive(state);
                clearBlurEffects(window, state);
                restoreCandidateTextColors(state);
                releaseWindowNavigation(window, state);
                state.ready = true;
                return;
            }
            int radiusPx = state.radiusPx;
            int customOpacity = state.customOpacity;
            if (state.windowBackgroundChanged && state.windowBlurRoot == root) {
                GboardFrostedGlassShape shape = GboardFrostedGlassShape.resolve(root, root.getBackground());
                if (radiusPx > 0 && canUseBackgroundBlur(context) && isBoundedSurface(window)
                        && canUseWindowShape(window, root, shape, state.location)) {
                    applyWindowBlur(window, root, shape, radiusPx, customOpacity, state);
                    reconcileWindowStrip(window, root, customOpacity, state);
                    state.ready = true;
                    updateGpuKeepAlive(decor, state);
                    return;
                }
                window.setBackgroundBlurRadius(0);
                state.windowBlurApplied = false;
                window.setBackgroundDrawable(state.originalWindowBackground);
                state.windowBackgroundChanged = false;
            }
            if (radiusPx <= 0) {
                clearBlurEffects(window, state);
                releaseWindowNavigation(window, state);
                applyThemeOpacity(decor, root, customOpacity, state);
                state.applied = true;
                state.ready = true;
                updateGpuKeepAlive(decor, state);
                return;
            }
            if (applyMiuiLocalBlur(window, decor, root, radiusPx, customOpacity, state)) {
                state.ready = true;
                updateGpuKeepAlive(decor, state);
                return;
            }
            GboardFrostedGlassShape shape = GboardFrostedGlassShape.resolve(root, root.getBackground());
            if (!canUseBackgroundBlur(context)
                    || state.localBlurDrawable != null || state.localRenderNode != null
                    || !isBoundedSurface(window) || !canUseWindowShape(window, root, shape, state.location)) {
                disable(window);
                return;
            }
            applyWindowBlur(window, root, shape, radiusPx, customOpacity, state);
            reconcileWindowStrip(window, root, customOpacity, state);
            state.ready = true;
            updateGpuKeepAlive(decor, state);
        } catch (Throwable ignored) {
            disable(window);
        }
    }

    private static void applyWindowBlur(Window window, View root, GboardFrostedGlassShape shape,
            int radiusPx, int customOpacity, State state) {
        if (!state.windowBackgroundChanged) {
            state.originalWindowBackground = window.getDecorView().getBackground();
        }
        applyThemeOpacity(window.getDecorView(), root, customOpacity, state);
        if (!state.windowBackgroundChanged || !shape.sameGeometry(state.windowShape)) {
            window.setBackgroundDrawable(transparentBackground(shape));
        }
        if (!state.windowBackgroundChanged || state.windowRadiusPx != radiusPx) {
            window.setBackgroundBlurRadius(radiusPx);
        }
        state.windowBackgroundChanged = true;
        state.windowBlurApplied = true;
        state.windowBlurRoot = root;
        state.windowShape = shape;
        state.windowRadiusPx = radiusPx;
        state.applied = true;
    }

    static boolean isBoundedSurface(int surfaceHeight, int displayHeight) {
        return surfaceHeight > 0 && displayHeight > 0
                && surfaceHeight < Math.round(displayHeight * 0.80f);
    }

    private static boolean isBoundedSurface(Window window) {
        View decor = window.getDecorView();
        if (decor == null || decor.getHeight() <= 0) {
            return false;
        }
        DisplayMetrics metrics = new DisplayMetrics();
        try {
            window.getWindowManager().getDefaultDisplay().getRealMetrics(metrics);
        } catch (Throwable ignored) {
            metrics.heightPixels = decor.getRootView().getHeight();
        }
        return isBoundedSurface(decor.getHeight(), metrics.heightPixels);
    }

    private static State stateFor(Window window) {
        synchronized (STATES) {
            State state = STATES.get(window);
            if (state == null) {
                state = new State(window);
                STATES.put(window, state);
            }
            return state;
        }
    }

    /** Host-test entry: resolves the root itself, then runs one normal apply pass. */
    private static boolean applyMiuiLocalBlur(Window window, View decor, int radiusPx,
            int customOpacity, State state) {
        ++state.pass;
        return applyMiuiLocalBlur(window, decor, resolveKeyboardRoot(decor, state),
                radiusPx, customOpacity, state);
    }

    private static boolean applyMiuiLocalBlur(Window window, View decor, View root, int radiusPx,
            int customOpacity, State state) {
        boolean applied = applyKeyboardLocalBlur(window, decor, root, radiusPx, customOpacity, state);
        boolean navigationApplied = false;
        if (applied && state.navigationEnabled) {
            Drawable theme = state.localBlurDrawable != null
                    ? state.localOriginalBackground : root == null ? null : root.getBackground();
            resolveNavigation(root, theme, state);
            if (state.navigation.blurFailureListener == null) {
                state.navigation.blurFailureListener = blurFailureListener(window, state);
            }
            Object previousNavBlur = state.navigation.blur;
            navigationApplied = state.navigation.update(root, state.navInput, state.navTint, radiusPx);
            if (navigationApplied && state.navigation.blur != null
                    && state.navigation.blur != previousNavBlur) {
                state.blurCommitPending = true;
            }
            if (!navigationApplied && state.navInput != null && NavigationSurface.supportsTint(state.navTint)
                    && !"strip backdrop unavailable".equals(state.navReason)) {
                state.navReason = "strip backdrop unavailable";
                Log.i(TAG, "navigation kept stock: " + state.navReason);
            }
        } else {
            state.navigation.clear();
            if (applied && !"disabled by setting".equals(state.navReason)) {
                state.navReason = "disabled by setting";
                Log.i(TAG, "navigation kept stock: disabled by setting");
            }
        }
        // Only join contours after the navigation backdrop actually exists. Reconfigure
        // on ownership transitions, including clone/backend failure after an earlier join.
        if (state.navigationJoined != navigationApplied) {
            state.navigationJoined = navigationApplied;
            if (applied) {
                applied = applyKeyboardLocalBlur(window, decor, root, radiusPx, customOpacity, state);
                if (!applied) {
                    state.navigationJoined = navigationApplied = false;
                    state.navigation.clear();
                }
            }
        }
        if (state.settingsLoaded) {
            boolean wantGlass = applied && navigationApplied && root != null
                    && KEYBOARD_ROOT_TAG.equals(root.getTag());
            // Window navigation styling is owned per transition. Gboard's own nav-color
            // refresh is re-styled by the rra.f hook; layouts (configuration/inset changes)
            // re-assert it here. A stable frame performs no Window reads or writes.
            if (wantGlass) {
                if (!Boolean.TRUE.equals(state.seamlessGlass) || state.seamlessWindowAlpha >= 0
                        || state.structurePass == state.pass) {
                    state.seamlessWindowAlpha = -1;
                    if (!GboardSeamlessNavBarRuntime.onFrostedSurfaceApplied(window)) {
                        // Keep the panel blur, but do not retry an unsupported Window every draw.
                        // A later show/configure/layout refresh may admit navigation again.
                        state.navigationEnabled = state.navigationJoined = false;
                        state.navigation.clear();
                        state.seamlessGlass = Boolean.FALSE;
                        GboardSeamlessNavBarRuntime.restore(window);
                        return applyKeyboardLocalBlur(window, decor, root, radiusPx, customOpacity, state);
                    }
                    state.seamlessGlass = Boolean.TRUE;
                }
            } else if (applied) {
                reconcileWindowStrip(window, root, customOpacity, state);
            } else {
                releaseWindowNavigation(window, state);
            }
        }
        return applied;
    }

    /**
     * Below {@link #STOCK_STRIP_SDK} a docked keyboard usually has no InputView padding to take
     * over, so the opaque strip is the Window color. Follow the panel's alpha there; a system-drawn
     * strip keeps its color but has no local blur. A stable frame performs no Window writes.
     */
    private static void reconcileWindowStrip(Window window, View root, int customOpacity, State state) {
        int alpha = state.navigationEnabled ? windowStripAlpha(root, customOpacity, state) : -1;
        if (alpha < 0) {
            releaseWindowNavigation(window, state);
            return;
        }
        if (Boolean.TRUE.equals(state.seamlessGlass) && state.seamlessWindowAlpha == alpha
                && state.structurePass != state.pass) {
            return;
        }
        if (GboardSeamlessNavBarRuntime.onWindowStripApplied(window, alpha)) {
            state.seamlessGlass = Boolean.TRUE;
            state.seamlessWindowAlpha = alpha;
            return;
        }
        // Keep the panel, but do not retry an unsupported Window on every draw.
        state.navigationEnabled = false;
        releaseWindowNavigation(window, state);
    }

    private static void releaseWindowNavigation(Window window, State state) {
        state.seamlessWindowAlpha = -1;
        if (Boolean.FALSE.equals(state.seamlessGlass)) return;
        GboardSeamlessNavBarRuntime.restore(window);
        state.seamlessGlass = Boolean.FALSE;
    }

    /** The alpha the Window strip should take, or -1 when stock should keep it. */
    private static int windowStripAlpha(View root, int customOpacity, State state) {
        if (!NavigationSurface.usesWindowStrip(root)) return -1;
        Drawable theme = state.localBlurDrawable != null
                ? state.localOriginalBackground : root.getBackground();
        int alpha = customOpacity >= 0 ? customOpacity
                : effectiveAlpha(navigationTint(root, theme, state));
        return alpha >= 0 && alpha < OPAQUE ? alpha : -1;
    }

    private static int effectiveAlpha(Drawable drawable) {
        if (drawable == null) return -1;
        int alpha = drawable.getAlpha();
        if (drawable instanceof GradientDrawable gradient && gradient.getColor() != null) {
            int color = gradient.getColor().getColorForState(gradient.getState(),
                    gradient.getColor().getDefaultColor());
            return Math.round(alpha * Color.alpha(color) / (float) OPAQUE);
        }
        return alpha;
    }

    /** Holds the Window weakly: a State is the value of a WeakHashMap keyed by it. */
    private static Consumer<Throwable> blurFailureListener(Window window, State state) {
        WeakReference<Window> reference = new WeakReference<>(window);
        return failure -> {
            // The panel and the strip can both fail in one frame; that is one failed session.
            if (!state.blurDrawFailureCounted) {
                state.blurDrawFailureCounted = true;
                BLUR_DRAW_FAILURES.incrementAndGet();
            }
            Window current = reference.get();
            View decor = current == null ? null : current.getDecorView();
            // Called from draw: leave restoring the View tree to the next message.
            if (decor != null) {
                decor.post(() -> cleanupStep(() -> {
                    if (isCurrent(current, state)) disable(current);
                }));
            }
            Log.w(TAG, "blur drawable failed to draw; using the theme for this keyboard session",
                    failure);
        };
    }

    /** Resolves the navigation admission and tint once per apply pass. */
    private static void resolveNavigation(View root, Drawable original, State state) {
        if (state.navPass == state.pass && state.navRoot == root && state.navOriginal == original) return;
        state.navPass = state.pass;
        state.navRoot = root;
        state.navOriginal = original;
        state.navInput = state.navigationEnabled
                ? NavigationSurface.navigationInput(root, state.location, state.inputLocation) : null;
        state.navTint = state.navInput == null ? null : navigationTint(root, original, state);
        String reason = !state.navigationEnabled ? "disabled by setting"
                : state.navInput == null ? NavigationSurface.rejectReason
                : !NavigationSurface.supportsTint(state.navTint) ? "unsupported tint " + describe(state.navTint)
                : null;
        if (!java.util.Objects.equals(reason, state.navReason)) {
            state.navReason = reason;
            Log.i(TAG, reason == null ? "navigation admitted" : "navigation kept stock: " + reason);
        }
    }

    private static String describe(Drawable drawable) {
        if (drawable == null) return "null";
        if (drawable instanceof GradientDrawable gradient) {
            return "GradientDrawable shape=" + gradient.getShape() + " color="
                    + (gradient.getColor() != null) + " state=" + (drawable.getConstantState() != null);
        }
        return drawable.getClass().getName();
    }

    private static Drawable navigationTheme(View root, State state) {
        // Same answer as a depth-first search of root for the first visible body area with a
        // background, served from the discovered surface targets (kept in DFS order).
        if (root == null || root.getVisibility() != View.VISIBLE) return null;
        for (int i = 0; i < state.targets.size(); i++) {
            Target target = state.targets.get(i);
            if ((target.kinds & TARGET_SURFACE) == 0
                    || !target.tag.contains(".keyboard-body-area")) continue;
            View view = target.view.get();
            if (view == null || view.getBackground() == null) continue;
            if (visibleWithin(view, root)) return view.getBackground();
        }
        return null;
    }

    private static boolean visibleWithin(View view, View root) {
        View current = view;
        while (current != null) {
            if (current.getVisibility() != View.VISIBLE) return false;
            if (current == root) return true;
            current = current.getParent() instanceof View parent ? parent : null;
        }
        return false;
    }

    private static Drawable navigationTint(View root, Drawable theme, State state) {
        // Official color themes may intentionally give the outline/header a different
        // shade. Continue the key area's actual palette and its live color filter.
        Drawable body = navigationTheme(root, state);
        return opacityTarget(body != null ? body : theme);
    }

    private static boolean applyKeyboardLocalBlur(Window window, View decor, View keyboardRoot,
            int radiusPx, int customOpacity, State state) {
        try {
            if (keyboardRoot == null) return false;
            // Surface targets (and the navigation body tint) come from one discovery.
            ensureTargets(decor, keyboardRoot, state);
            // A theme can replace the background on the same View. Never use our own
            // composite as a new theme source or stack another blur layer on it.
            if (state.localBlurDrawable != null
                    && (state.localBlurView != keyboardRoot
                    || keyboardRoot.getBackground() != state.localCombinedBackground
                    || movedToAnotherWindow(keyboardRoot, state.localBlurWindowToken))) {
                restoreLocalBackground(state);
            }
            Drawable original = state.localBlurView == keyboardRoot
                    && state.localBlurDrawable != null
                    ? state.localOriginalBackground : keyboardRoot.getBackground();
            GboardFrostedGlassShape shape = GboardFrostedGlassShape.resolve(keyboardRoot, original);
            if (shape == null) return false;
            // The lower edge is internal when the glass continues into the nav area.
            // Use a session-owned shape; never rewrite the theme or its saved radii.
            boolean joined = false;
            if (state.navigationEnabled && state.navigationJoined) {
                resolveNavigation(keyboardRoot, original, state);
                joined = state.navInput != null && NavigationSurface.supportsTint(state.navTint)
                        && keyboardRoot.getWidth() == state.navInput.getWidth()
                        && shape.bounds.left == 0 && shape.bounds.top == 0
                        && shape.bounds.right == keyboardRoot.getWidth()
                        && shape.bounds.bottom == keyboardRoot.getHeight()
                        && (shape.bottomLeft > 0 || shape.bottomRight > 0);
            }
            if (joined) shape = shape.withoutBottomCorners();
            applyThemeOpacity(decor, keyboardRoot, customOpacity, state);
            if (state.localRenderNode != null && state.localRenderRoot == keyboardRoot
                    && state.localRadiusPx == radiusPx && shape.sameGeometry(state.localShape)) {
                return state.applied;
            }
            if (state.localBlurView == keyboardRoot && state.localBlurDrawable != null) {
                if (state.localRadiusPx != radiusPx || !shape.sameGeometry(state.localShape)) {
                    configureBlurDrawable(state.localBlurDrawable, radiusPx, shape);
                    ((ThemeBlurBackground) state.localCombinedBackground).updateBounds(
                            shape, keyboardRoot.getWidth(), keyboardRoot.getHeight(), joined);
                    state.localRadiusPx = radiusPx;
                    state.localShape = shape;
                    keyboardRoot.invalidate();
                    keyboardRoot.invalidateOutline();
                }
                return true;
            }
            Object blurDrawable = null;
            try {
                blurDrawable = createBackgroundBlurDrawable(keyboardRoot, radiusPx, shape);
            } catch (ReflectiveOperationException unavailable) {
                // OEM RenderNode is a separate fallback, not a reason to invent geometry.
            }
            if (blurDrawable != null) {
                // A previous backend may have covered a larger surface. Do not leave it
                // underneath a newly available keyboard-local drawable.
                if (state.localRenderNode != null || state.windowBackgroundChanged) {
                    clearRenderNode(state);
                    window.setBackgroundBlurRadius(0);
                    state.windowBlurApplied = false;
                    if (state.windowBackgroundChanged) {
                        window.setBackgroundDrawable(state.originalWindowBackground);
                        state.windowBackgroundChanged = false;
                    }
                }
                ThemeBlurBackground combined = new ThemeBlurBackground(original, (Drawable) blurDrawable);
                combined.updateBounds(shape, keyboardRoot.getWidth(), keyboardRoot.getHeight(), joined);
                combined.setBlurFailureListener(blurFailureListener(window, state));
                keyboardRoot.setBackground(combined);
                keyboardRoot.invalidate();
                state.localBlurView = keyboardRoot;
                state.localBlurWindowToken = keyboardRoot.getWindowToken();
                state.localBlurDrawable = blurDrawable;
                state.localOriginalBackground = original;
                state.localCombinedBackground = combined;
                state.localRadiusPx = radiusPx;
                state.localShape = shape;
                state.blurCommitPending = true;
                state.applied = true;
                Log.i(TAG, "applied local radius=" + radiusPx + " corners="
                        + shape.topLeft + "," + shape.topRight + ","
                        + shape.bottomLeft + "," + shape.bottomRight);
                return true;
            }
            View rootDecor = keyboardRoot.getRootView();
            if (rootDecor == null) {
                return false;
            }
            Field renderNodeField = View.class.getDeclaredField("mRenderNode");
            renderNodeField.setAccessible(true);
            Object renderNode = renderNodeField.get(rootDecor);
            if (renderNode == null) {
                return false;
            }
            Class<?> renderNodeClass = renderNode.getClass();
            Method setMode = renderNodeClass.getDeclaredMethod(
                    "setBackgroundBlurMode", int.class);
            Method setRadius = renderNodeClass.getDeclaredMethod(
                    "setBackgroundBlurRadius", int.class);
            Method setScale = renderNodeClass.getDeclaredMethod(
                    "setBackgroundBlurScaleRatio", float.class);
            Method setPath = renderNodeClass.getDeclaredMethod(
                    "setMiBackgroundBlurPath", Path.class);
            setMode.setAccessible(true);
            setRadius.setAccessible(true);
            setScale.setAccessible(true);
            setPath.setAccessible(true);
            int[] keyboardLocation = new int[2];
            int[] decorLocation = new int[2];
            keyboardRoot.getLocationInWindow(keyboardLocation);
            rootDecor.getLocationInWindow(decorLocation);
            float left = keyboardLocation[0] - decorLocation[0];
            float top = keyboardLocation[1] - decorLocation[1];
            Path blurPath = shape.path(left, top);
            // Save before the first mutation so even a partially failing OEM call is cleaned up.
            state.localBlurView = rootDecor;
            state.localRenderNode = renderNode;
            boolean modeApplied = Boolean.TRUE.equals(setMode.invoke(renderNode, 1));
            boolean radiusApplied = Boolean.TRUE.equals(setRadius.invoke(renderNode, radiusPx));
            setScale.invoke(renderNode, 0.5f);
            setPath.invoke(renderNode, blurPath);
            try {
                Method enhance = renderNodeClass.getDeclaredMethod(
                        "setMiBackgroundBlurEnhanceFlag", int.class);
                enhance.setAccessible(true);
                enhance.invoke(renderNode, 1);
            } catch (Throwable ignored) {
                // Enhancement is optional; mode + radius own the effect.
            }
            // Xiaomi's RenderNode path only becomes a backdrop sample when the Window
            // compositor blur is enabled as well. The path above clips it to the keyboard root.
            window.clearFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND);
            window.setBackgroundBlurRadius(radiusPx);
            state.windowBlurApplied = true;
            rootDecor.invalidate();
            state.localBlurView = rootDecor;
            state.localRenderNode = renderNode;
            state.applied = modeApplied || radiusApplied;
            if (state.applied) {
                state.localRenderRoot = keyboardRoot;
                state.localRadiusPx = radiusPx;
                state.localShape = shape;
            }
            return state.applied;
        } catch (Throwable throwable) {
            Log.w(TAG, "clipped blur unavailable: " + throwable.getClass().getSimpleName(),
                    throwable);
            return false;
        }
    }

    private static Object createBackgroundBlurDrawable(View target, int radiusPx,
            GboardFrostedGlassShape shape)
            throws ReflectiveOperationException {
        if (BLUR_DRAW_FAILURES.get() >= MAX_BLUR_DRAW_FAILURES) return null;
        Method getViewRoot = View.class.getDeclaredMethod("getViewRootImpl");
        getViewRoot.setAccessible(true);
        Object viewRoot = getViewRoot.invoke(target);
        if (viewRoot == null) {
            return null;
        }
        Method create = viewRoot.getClass().getDeclaredMethod("createBackgroundBlurDrawable");
        create.setAccessible(true);
        Object drawable = create.invoke(viewRoot);
        if (!(drawable instanceof Drawable)) {
            return null;
        }
        configureBlurDrawable(drawable, radiusPx, shape);
        Method setVisible = drawable.getClass().getDeclaredMethod(
                "setVisible", boolean.class, boolean.class);
        setVisible.setAccessible(true);
        setVisible.invoke(drawable, true, false);
        return drawable;
    }

    /**
     * A blur drawable reports to the ViewRootImpl that created it, and the Window token is unique
     * per ViewRootImpl. A root re-added to a new one must get a new drawable; a momentarily
     * detached root has no token and keeps what it has.
     */
    private static boolean movedToAnotherWindow(View view, Object token) {
        Object current = view.getWindowToken();
        return current != null && current != token;
    }

    private static void configureBlurDrawable(Object drawable, int radiusPx,
            GboardFrostedGlassShape shape) throws ReflectiveOperationException {
        Method setRadius = drawable.getClass().getDeclaredMethod("setBlurRadius", int.class);
        setRadius.setAccessible(true);
        setRadius.invoke(drawable, radiusPx);
        try {
            Method setCorners = drawable.getClass().getDeclaredMethod("setCornerRadius",
                    float.class, float.class, float.class, float.class);
            setCorners.setAccessible(true);
            setCorners.invoke(drawable, shape.topLeft, shape.topRight,
                    shape.bottomLeft, shape.bottomRight);
        } catch (NoSuchMethodException unavailable) {
            if (!shape.isUniform()) throw unavailable;
            Method setCorner = drawable.getClass().getDeclaredMethod("setCornerRadius", float.class);
            setCorner.setAccessible(true);
            setCorner.invoke(drawable, shape.topLeft);
        }
    }

    private static View findKeyboardRoot(View decor) {
        View root = findUsableViewWithTag(decor, KEYBOARD_ROOT_TAG);
        return root != null ? root : findUsableViewWithTag(decor, FLOATING_KEYBOARD_ROOT_TAG);
    }

    private static boolean isDockedKeyboardRoot(View root) {
        return root != null && KEYBOARD_ROOT_TAG.equals(root.getTag());
    }

    private static boolean isFloatingKeyboardActive(View decor) {
        if (decor == null) return false;
        return findUsableViewWithTag(decor, KEYBOARD_ROOT_TAG) == null
                && findUsableViewWithTag(decor, FLOATING_KEYBOARD_ROOT_TAG) != null;
    }

    /**
     * Reuses the last root while the structure is unchanged. A docked/floating switch,
     * reinflate or new root is laid out (structureDirty) or detaches the old root; a tag
     * that appears later without layout is still found because a miss searches every pass.
     */
    private static View resolveKeyboardRoot(View decor, State state) {
        View cached = state.rootCache;
        if (!state.structureDirty && cached != null && state.rootCacheTag != null
                && state.rootCacheTag.equals(cached.getTag())
                && cached.isAttachedToWindow() && isUsableRoot(cached)
                && cached.getRootView() == decor) {
            return cached;
        }
        View root = findKeyboardRoot(decor);
        state.rootCache = root;
        state.rootCacheTag = root == null ? null : root.getTag();
        return root;
    }

    private static boolean canUseWindowShape(Window window, View root,
            GboardFrostedGlassShape shape) {
        return canUseWindowShape(window, root, shape, new int[2]);
    }

    private static boolean canUseWindowShape(Window window, View root,
            GboardFrostedGlassShape shape, int[] location) {
        if (root == null || shape == null || !shape.isUniform()) return false;
        View decor = window.getDecorView();
        root.getLocationInWindow(location);
        return location[0] == 0 && location[1] == 0
                && shape.bounds.left == 0 && shape.bounds.top == 0
                && shape.bounds.right == decor.getWidth() && shape.bounds.bottom == decor.getHeight();
    }

    /** Preserve the theme outline, except at a validated internal navigation join. */
    private static final class ThemeBlurBackground extends GboardFrostedGlassLayerDrawable {
        private final Drawable theme;
        private Path joinedPath;

        ThemeBlurBackground(Drawable theme, Drawable blur) {
            super(theme == null ? new Drawable[]{blur} : new Drawable[]{theme, blur}, blur);
            this.theme = theme;
        }

        void updateBounds(GboardFrostedGlassShape shape, int width, int height, boolean joined) {
            joinedPath = joined ? shape.path(0, 0) : null;
            setLayerInset(getNumberOfLayers() - 1, shape.bounds.left, shape.bounds.top,
                    width - shape.bounds.right, height - shape.bounds.bottom);
        }

        @Override public void getOutline(Outline outline) {
            try {
                if (joinedPath != null) outline.setPath(joinedPath);
                else if (theme != null) theme.getOutline(outline);
                else outline.setEmpty();
            } catch (Throwable ignored) {
                // Runs during the View traversal, outside every lifecycle boundary.
                outline.setEmpty();
            }
        }
    }

    private static View findUsableViewWithTag(View view, String expectedTag) {
        if (view == null) {
            return null;
        }
        Object tag = view.getTag();
        if (expectedTag.equals(tag) && isUsableRoot(view)) {
            return view;
        }
        if (view instanceof android.view.ViewGroup group) {
            for (int index = 0; index < group.getChildCount(); index++) {
                View match = findUsableViewWithTag(group.getChildAt(index), expectedTag);
                if (match != null) {
                    return match;
                }
            }
        }
        return null;
    }

    private static boolean isUsableRoot(View view) {
        return view.getVisibility() == View.VISIBLE
                && view.getWidth() > 0
                && view.getHeight() > 0
                && view.isShown();
    }

    /** Host-test entry: one pass over {@code scope}, which is both search scope and root. */
    private static void applyThemeOpacity(View scope, int customOpacity, State state) {
        ++state.pass;
        applyThemeOpacity(scope, scope, customOpacity, state);
    }

    /**
     * Applies the theme/key opacity to the discovered targets only. Full discovery runs
     * when the structure may have changed; a draw-only frame touches O(targets) views.
     */
    private static void applyThemeOpacity(View decor, View root, int customOpacity, State state) {
        if (decor == null) return;
        ensureTargets(decor, root, state);
        if (state.customKeyOpacity < 0) restoreKeyOpacity(state);
        boolean nightMode = isNightMode(decor.getContext());
        int brightCandidateColor = 0;
        for (int i = 0; i < state.targets.size(); i++) {
            Target target = state.targets.get(i);
            View view = target.view.get();
            if (view == null || !target.tagMatches(view)
                    || (view != decor && view.getParent() == null)) {
                // Removed or re-tagged without a layout pass: rediscover once in this pass.
                if (state.structurePass != state.pass) {
                    discoverTargets(decor, root, state);
                    i = -1;
                    brightCandidateColor = 0;
                }
                continue;
            }
            if ((target.kinds & TARGET_KEY) != 0 && state.customKeyOpacity >= 0) {
                applyKeyOpacity(view, view.getBackground(), state);
            }
            // The action-key fill can be an image separate from its foreground icon.
            if ((target.kinds & TARGET_ACTION_KEY) != 0 && state.customKeyOpacity >= 0) {
                applyKeyOpacity(view, view.getBackground(), state);
                if (view instanceof android.widget.ImageView image)
                    applyKeyOpacity(view, image.getDrawable(), state);
            }
            if ((target.kinds & TARGET_SURFACE) != 0) {
                applySurfaceOpacity(view, customOpacity, state);
            }
            if ((target.kinds & TARGET_CANDIDATES_TEXT) != 0
                    && view instanceof android.widget.TextView tv
                    && tv.getVisibility() == View.VISIBLE) {
                int color = tv.getCurrentTextColor();
                if (Color.alpha(color) > 0 && colorLuminance(color) >= 170f
                        && brightCandidateColor == 0) {
                    brightCandidateColor = color;
                }
            }
        }
        if (nightMode || brightCandidateColor != 0) {
            int fallbackLight = brightCandidateColor != 0
                    ? brightCandidateColor : CANDIDATE_TEXT_LIGHT_COLOR;
            for (int i = 0; i < state.targets.size(); i++) {
                Target target = state.targets.get(i);
                if ((target.kinds & TARGET_CANDIDATES_TEXT) == 0) continue;
                View view = target.view.get();
                if (view instanceof android.widget.TextView tv
                        && view.getParent() != null
                        && tv.getVisibility() == View.VISIBLE) {
                    fixDarkCandidateTextColor(tv, fallbackLight, state);
                }
            }
        }
    }

    private static void applySurfaceOpacity(View view, int customOpacity, State state) {
        Drawable background = view == state.localBlurView && state.localBlurDrawable != null
                && view.getBackground() == state.localCombinedBackground
                ? state.localOriginalBackground : view.getBackground();
        background = opacityTarget(background);
        if (background == null) return;
        SurfaceAlpha saved = state.originalSurfaceAlphas.get(background);
        if (saved == null) {
            saved = new SurfaceAlpha(background.getAlpha());
            state.originalSurfaceAlphas.put(background, saved);
        }
        int alpha = customOpacity >= 0 ? customOpacity : saved.original;
        int current = background.getAlpha();
        if (saved.requested != alpha || saved.observed != current) {
            if (current != alpha) setSurfaceAlpha(background, alpha);
            saved.requested = alpha;
            saved.observed = background.getAlpha();
            if (saved.observed != current) view.invalidate();
        }
    }

    /** Runs discovery at most once per pass, and only when the structure may have changed. */
    private static void ensureTargets(View decor, View root, State state) {
        if (state.targetsPass == state.pass) return;
        if (state.structureDirty || state.targetsRoot != root
                || (root instanceof android.view.ViewGroup group
                        && group.getChildCount() != state.targetsRootChildCount)) {
            discoverTargets(decor, root, state);
        }
        state.targetsPass = state.pass;
    }

    private static void discoverTargets(View decor, View root, State state) {
        state.targets.clear();
        if (state.containerLayoutListener == null) {
            state.containerLayoutListener = (v, l, t, r, b, ol, ot, orr, ob) -> {
                state.structureDirty = true;
            };
        }
        if (!state.observedContainers.isEmpty()) {
            for (ViewGroup existing : state.observedContainers.keySet()) {
                cleanupStep(() -> existing.removeOnLayoutChangeListener(state.containerLayoutListener));
            }
            state.observedContainers.clear();
        }
        collectTargets(decor, false, state);
        state.targetsRoot = root;
        state.targetsRootChildCount = root instanceof android.view.ViewGroup group
                ? group.getChildCount() : -1;
        state.structureDirty = false;
        state.targetsPass = state.pass;
        state.structurePass = state.pass;
        pruneKeyAlphas(state);
        pruneCandidateTextColors(state);
    }

    private static boolean isCandidateTag(String tag) {
        return tag != null && (tag.startsWith(".candidates-area")
                || tag.equals(".candidates")
                || tag.startsWith(".candidates.")
                || tag.startsWith(".candidate-holder")
                || tag.contains(".for-candidate-key")
                || tag.startsWith(".reading-text-candidates-holder"));
    }

    private static void collectTargets(View view, boolean insideCandidates, State state) {
        if (view == null) return;
        String tag = view.getTag() instanceof String s ? s : null;
        boolean nextCandidates = insideCandidates || isCandidateTag(tag);
        int kinds = tag != null ? targetKinds(tag) : 0;
        if (nextCandidates && view instanceof android.widget.TextView) {
            kinds |= TARGET_CANDIDATES_TEXT;
        }
        if (kinds != 0) {
            state.targets.add(new Target(view, tag, kinds));
        }
        if (view instanceof android.view.ViewGroup group) {
            if ((nextCandidates || (tag != null && tag.contains(".keyboard-header-area")))
                    && !state.observedContainers.containsKey(group)) {
                group.addOnLayoutChangeListener(state.containerLayoutListener);
                state.observedContainers.put(group, Boolean.TRUE);
            }
            for (int index = 0; index < group.getChildCount(); index++) {
                collectTargets(group.getChildAt(index), nextCandidates, state);
            }
        }
    }

    static int targetKinds(String tag) {
        // Candidate fills belong to the theme, including their transparent released state.
        // Tracking a pressed fill here can make that released state visible again.
        if (tag.endsWith(".for-candidate-key") || tag.contains(".for-candidate-key.")) return 0;
        int kinds = 0;
        if (tag.equals(".keytop") || tag.startsWith(".keytop.")
                || tag.equals(".space_bar") || tag.startsWith(".space_bar.")
                || tag.equals(".background-icon.for-mic")
                || tag.startsWith(".background-icon.for-mic.")
                || tag.equals(".access-point-menu-icon")
                || tag.startsWith(".access-point-menu-icon.")) {
            kinds |= TARGET_KEY;
        }
        if (tag.equals(".background-icon.for-action-key")
                || tag.startsWith(".background-icon.for-action-key.")) {
            kinds |= TARGET_ACTION_KEY;
        }
        if (isThemeSurfaceTag(tag)) kinds |= TARGET_SURFACE;
        return kinds;
    }

    /** Restores key fills whose views were replaced, so the session map does not grow. */
    private static void pruneKeyAlphas(State state) {
        if (state.originalKeyAlphas.isEmpty()) return;
        Map<Drawable, Boolean> live = new IdentityHashMap<>();
        for (Target target : state.targets) {
            if ((target.kinds & (TARGET_KEY | TARGET_ACTION_KEY)) == 0) continue;
            View view = target.view.get();
            if (view == null) continue;
            Drawable background = opacityTarget(view.getBackground());
            if (background != null) live.put(background, Boolean.TRUE);
            if (view instanceof android.widget.ImageView image) {
                Drawable drawable = opacityTarget(image.getDrawable());
                if (drawable != null) live.put(drawable, Boolean.TRUE);
            }
        }
        var entries = state.originalKeyAlphas.entrySet().iterator();
        while (entries.hasNext()) {
            Map.Entry<Drawable, SurfaceAlpha> entry = entries.next();
            if (live.containsKey(entry.getKey())) continue;
            try { setSurfaceAlpha(entry.getKey(), entry.getValue().original); }
            catch (Throwable ignored) { /* A detached drawable must not block pruning. */ }
            entries.remove();
        }
    }

    private static final class Target {
        final WeakReference<View> view;
        final String tag;
        final int kinds;

        Target(View view, String tag, int kinds) {
            this.view = new WeakReference<>(view);
            this.tag = tag;
            this.kinds = kinds;
        }

        boolean tagMatches(View current) {
            return tag == null ? current.getTag() == null : tag.equals(current.getTag());
        }
    }

    private static void applyKeyOpacity(View view, Drawable source, State state) {
        Drawable target = opacityTarget(source);
        if (target == null) return;
        SurfaceAlpha saved = state.originalKeyAlphas.get(target);
        int current = target.getAlpha();
        if (saved == null) {
            // Transparent placeholders are not visible keycaps; do not create a fill.
            if (current == 0) return;
            target.mutate();
            saved = new SurfaceAlpha(current);
            state.originalKeyAlphas.put(target, saved);
        } else if (current == 0 && saved.observed != 0) {
            // Theme state transition returned to a transparent idle/released fill.
            state.originalKeyAlphas.remove(target);
            return;
        }
        int alpha = state.customKeyOpacity;
        if (saved.requested != alpha || saved.observed != current) {
            if (current != alpha) setSurfaceAlpha(target, alpha);
            saved.requested = alpha;
            saved.observed = target.getAlpha();
            if (saved.observed != current) view.invalidate();
        }
    }

    private static void restoreKeyOpacity(State state) {
        restoreAlphas(state.originalKeyAlphas);
    }

    private static void restoreAlphas(Map<Drawable, SurfaceAlpha> alphas) {
        if (alphas.isEmpty()) return;
        for (Map.Entry<Drawable, SurfaceAlpha> entry : alphas.entrySet()) {
            try { setSurfaceAlpha(entry.getKey(), entry.getValue().original); }
            catch (Throwable ignored) { /* A bad theme drawable must not strand the other surfaces. */ }
        }
        alphas.clear();
    }

    private static Drawable opacityTarget(Drawable drawable) {
        // Some stock wrappers intentionally reject setAlpha; their public child still
        // supports it. Keep the wrapper installed so its outline/state/shape remain stock.
        // For RippleDrawable (e.g. header access-point pills), fade only the background
        // fill layer so the ripple mask and press highlight remain untouched.
        for (int depth = 0; depth < 16; depth++) {
            if (drawable instanceof DrawableWrapper wrapper) {
                drawable = wrapper.getDrawable();
            } else if (drawable instanceof android.graphics.drawable.RippleDrawable ripple) {
                Drawable background = ripple.findDrawableByLayerId(android.R.id.background);
                if (background == null || background == drawable) return null;
                drawable = background;
            } else {
                break;
            }
        }
        return drawable;
    }

    private static void setSurfaceAlpha(Drawable drawable, int alpha) {
        if (drawable instanceof ColorDrawable color) {
            // ColorDrawable.setAlpha multiplies its base color alpha and can read back
            // 76 for an opaque color requested at 77. Override only the alpha channel;
            // this also makes restoring a translucent original exact, without RGB drift.
            color.setColor((color.getColor() & 0x00ffffff) | (alpha << 24));
        } else {
            drawable.setAlpha(alpha);
        }
    }

    private static final class SurfaceAlpha {
        final int original;
        int requested = -1;
        int observed;

        SurfaceAlpha(int original) {
            this.original = original;
            observed = original;
        }
    }

    private static boolean isThemeSurfaceTag(String tag) {
        return tag.equals(".keyboard-base-area")
                || tag.equals(".keyboard-base-area.keyboard-outline")
                || tag.contains(".keyboard-header-area")
                || tag.contains(".keyboard-body-area")
                || tag.startsWith(".candidates-area");
    }

    private static void restoreLocalBackground(State state) {
        restoreKeyOpacity(state);
        restoreCandidateTextColors(state);
        state.navigation.clear();
        state.navigationJoined = false;
        restoreAlphas(state.originalSurfaceAlphas);
        if (state.localBlurView != null && state.localBlurDrawable != null) {
            cleanupStep(() -> {
                if (state.localBlurView.getBackground() == state.localCombinedBackground)
                    state.localBlurView.setBackground(state.localOriginalBackground);
            });
            cleanupStep(() -> state.localBlurView.invalidate());
            // Drop the compositor region now instead of waiting for positionLost on a later frame.
            Object blur = state.localBlurDrawable;
            if (blur instanceof Drawable drawable) cleanupStep(() -> drawable.setVisible(false, false));
        }
        state.localBlurView = null;
        state.localBlurWindowToken = null;
        state.localBlurDrawable = null;
        state.localOriginalBackground = null;
        state.localCombinedBackground = null;
        state.localShape = null;
    }

    private static Drawable transparentBackground(GboardFrostedGlassShape shape) {
        GradientDrawable background = new GradientDrawable();
        background.setColor(Color.TRANSPARENT);
        background.setCornerRadius(shape.topLeft);
        return background;
    }

    private static boolean isCurrent(Window window, State state) {
        synchronized (STATES) {
            return STATES.get(window) == state;
        }
    }

    private static void clearRenderNode(State state) throws ReflectiveOperationException {
        if (state.localRenderNode == null) return;
        Class<?> type = state.localRenderNode.getClass();
        Method radius = type.getDeclaredMethod("setBackgroundBlurRadius", int.class);
        Method mode = type.getDeclaredMethod("setBackgroundBlurMode", int.class);
        radius.setAccessible(true);
        mode.setAccessible(true);
        radius.invoke(state.localRenderNode, 0);
        mode.invoke(state.localRenderNode, 0);
        state.localRenderNode = null;
        state.localRenderRoot = null;
        if (state.localBlurView != null) state.localBlurView.invalidate();
    }

    private static void disable(Window window) {
        State state;
        synchronized (STATES) {
            state = STATES.remove(window);
        }
        if (state == null) {
            cleanupStep(() -> GboardSeamlessNavBarRuntime.restore(window));
            return;
        }
        ++state.layoutGeneration;
        state.hiding = false;
        state.blurCommitPending = false;
        cleanupStep(() -> stopGpuKeepAlive(state));
        cleanupStep(() -> cancelBlurCommitRedraw(state));
        cleanupStep(() -> cancelHideRestore(state));
        cleanupStep(() -> cancelFallback(state));
        cleanupStep(() -> detachObservers(state));
        clearBlurEffects(window, state);
        cleanupStep(() -> restoreCandidateTextColors(state));
        cleanupStep(() -> restoreInputPaddings(window, state));
        cleanupStep(() -> restoreKeyboardLayout(state));
        cleanupStep(() -> window.setLayout(state.originalWidth, state.originalHeight));
        cleanupStep(() -> window.setGravity(state.originalGravity));
        cleanupStep(() -> GboardSeamlessNavBarRuntime.restore(window));
        Log.i(TAG, "cleared");
    }

    private static void clearBlurEffects(Window window, State state) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && state.windowBlurApplied) {
            cleanupStep(() -> window.setBackgroundBlurRadius(0));
            state.windowBlurApplied = false;
        }
        if (state.localRenderNode != null) {
            cleanupStep(() -> {
                try {
                    clearRenderNode(state);
                } catch (ReflectiveOperationException unavailable) {
                    throw new IllegalStateException(unavailable);
                }
            });
            state.localRenderNode = null;
            state.localRenderRoot = null;
        }
        cleanupStep(() -> restoreLocalBackground(state));
        if (state.windowBackgroundChanged) {
            cleanupStep(() -> {
                window.setBackgroundDrawable(state.originalWindowBackground);
                View decor = window.getDecorView();
                if (decor != null) decor.setBackground(state.originalWindowBackground);
            });
            state.windowBackgroundChanged = false;
        }
        state.applied = false;
    }

    private static void cleanupStep(Runnable step) {
        try { step.run(); }
        catch (Throwable ignored) { /* Cleanup must not escape a draw or lifecycle callback. */ }
    }

    private static void ensureHiddenApiAccess() {
        if (HIDDEN_API_READY.get()) {
            return;
        }
        try {
            HiddenApiBypass.addHiddenApiExemptions("L");
            HIDDEN_API_READY.set(true);
            Log.i(TAG, "hidden API access enabled");
        } catch (Throwable failure) {
            Log.w(TAG, "hidden API access unavailable: "
                    + failure.getClass().getSimpleName());
        }
    }

    private static void constrainKeyboardSurface(View decor, State state) {
        View root = findVisibleViewWithTag(decor, KEYBOARD_ROOT_TAG);
        if (root == null) {
            root = findVisibleViewWithTag(decor, FLOATING_KEYBOARD_ROOT_TAG);
        }
        if (root == null) {
            Log.w(TAG, "keyboard surface tag not found");
            return;
        }
        boolean changed = setWrapContentBottom(root, state);
        View parent = root.getParent() instanceof View ? (View) root.getParent() : null;
        while (parent != null && parent != decor) {
            if ("com.google.android.libraries.inputmethod.inputview.InputView"
                    .equals(parent.getClass().getName())) {
                changed |= setWrapContentBottom(parent, state);
                break;
            }
            parent = parent.getParent() instanceof View ? (View) parent.getParent() : null;
        }
        View inputArea = decor.findViewById(android.R.id.inputArea);
        if (inputArea != null) changed |= setWrapContentBottom(inputArea, state);
        // setLayoutParams already requests layout for a changed View. An unchanged
        // configure/show must not start another decor layout pass.
        if (changed) root.requestLayout();
    }

    /** Returns whether the View's params were changed. */
    private static boolean setWrapContentBottom(View view, State state) {
        ViewGroup.LayoutParams params = view.getLayoutParams();
        if (params == null) return false;
        if (!state.originalLayouts.containsKey(view)) {
            state.originalLayouts.put(view, new LayoutSnapshot(view));
        }
        boolean changed = params.height != ViewGroup.LayoutParams.WRAP_CONTENT;
        params.height = ViewGroup.LayoutParams.WRAP_CONTENT;
        if (params instanceof android.widget.FrameLayout.LayoutParams frame) {
            changed |= frame.gravity != Gravity.BOTTOM;
            frame.gravity = Gravity.BOTTOM;
        }
        if (changed) view.setLayoutParams(params);
        return changed;
    }

    private static View findVisibleViewWithTag(View view, String expectedTag) {
        if (view == null) return null;
        if (expectedTag.equals(view.getTag()) && view.getVisibility() == View.VISIBLE) return view;
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                View found = findVisibleViewWithTag(group.getChildAt(i), expectedTag);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static Context contextOf(Window window) {
        try {
            Context context = window.getContext();
            while (context instanceof ContextWrapper wrapper && context != wrapper.getBaseContext()) {
                if (context instanceof InputMethodService) {
                    return context;
                }
                context = wrapper.getBaseContext();
            }
            return context;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Window windowOf(InputMethodService service) {
        try {
            Dialog dialog = service.getWindow();
            return dialog == null ? null : dialog.getWindow();
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** InputView.onDraw in the admitted 18.5.4 target paints only its nav padding. */
    private static final class NavigationSurface {
        private View input;
        private boolean originalWillNotDraw;
        private Drawable source;
        private Drawable tint;
        private Drawable blur;
        private LayerDrawable surface;
        private Object windowToken;
        Consumer<Throwable> blurFailureListener;
        private final Rect bounds = new Rect();
        private final Rect nextBounds = new Rect();
        private int radius;
        private android.content.res.ColorStateList color;
        private int[] drawableState;

        static boolean supportsTint(Drawable theme) {
            return theme != null && theme.getConstantState() != null
                    && (theme instanceof ColorDrawable || theme instanceof GradientDrawable gradient
                    && gradient.getShape() == GradientDrawable.RECTANGLE && gradient.getColor() != null);
        }

        /** {@code target} is this pass's {@link #navigationInput} result for {@code root}. */
        boolean update(View root, View target, Drawable theme, int radiusPx) {
            try {
                if (target == null || !supportsTint(theme)) {
                    clear();
                    return false;
                }
                android.content.res.ColorStateList nextColor = theme instanceof GradientDrawable g
                        ? g.getColor() : null;
                nextBounds.set(0, target.getHeight() - target.getPaddingBottom(),
                        target.getWidth(), target.getHeight());
                if (input != target || source != theme || movedToAnotherWindow(target, windowToken)) {
                    clear();
                    Drawable nextTint = theme.getConstantState().newDrawable().mutate();
                    if (nextTint instanceof GradientDrawable g) {
                        g.setCornerRadii(null);
                        g.setCornerRadius(0);
                    }
                    Drawable nextBlur = (Drawable) createBackgroundBlurDrawable(target,
                            radiusPx, GboardFrostedGlassShape.rectangle(nextBounds));
                    if (nextBlur == null) return false;
                    input = target;
                    windowToken = target.getWindowToken();
                    originalWillNotDraw = target.willNotDraw();
                    source = theme;
                    tint = nextTint;
                    blur = nextBlur;
                    // BackgroundBlurDrawable cuts a transparent hole for the compositor.
                    // Draw the tint after that hole, as the keyboard's child surfaces do.
                    GboardFrostedGlassLayerDrawable layers = new GboardFrostedGlassLayerDrawable(
                            new Drawable[]{blur, tint}, blur);
                    layers.setBlurFailureListener(blurFailureListener);
                    surface = layers;
                    surface.setBounds(nextBounds);
                    bounds.set(nextBounds);
                    radius = radiusPx;
                    target.getOverlay().add(surface);
                }
                // InputView.a() can re-enable its stock opaque nav paint after a
                // palette/inset refresh. Reassert ownership before each glass draw.
                if (!target.willNotDraw()) target.setWillNotDraw(true);
                if (theme instanceof GradientDrawable && !java.util.Objects.equals(color, nextColor)) {
                    ((GradientDrawable) tint).setColor(nextColor);
                    color = nextColor;
                } else if (theme instanceof ColorDrawable c
                        && ((ColorDrawable) tint).getColor() != c.getColor()) {
                    ((ColorDrawable) tint).setColor(c.getColor());
                }
                if (tint.getAlpha() != theme.getAlpha()) setSurfaceAlpha(tint, theme.getAlpha());
                // ConstantState does not retain the live filter applied by Gboard's
                // theme renderer; base RGB alone can differ from the visible panel.
                if (tint.getColorFilter() != theme.getColorFilter()) tint.setColorFilter(theme.getColorFilter());
                if (tint.isStateful()) {
                    // View returns the same array until its drawable state is refreshed.
                    int[] nextState = root.getDrawableState();
                    if (nextState != drawableState) {
                        tint.setState(nextState);
                        drawableState = nextState;
                    }
                }
                if (!bounds.equals(nextBounds)) {
                    surface.setBounds(nextBounds);
                    bounds.set(nextBounds);
                }
                if (radius != radiusPx) {
                    configureBlurDrawable(blur, radiusPx,
                            GboardFrostedGlassShape.rectangle(nextBounds));
                    radius = radiusPx;
                }
                return true;
            } catch (Throwable ignored) {
                // If this backend cannot blur a separate strip, leave stock navigation intact.
                clear();
                return false;
            }
        }

        /** Why the last {@link #navigationInput} call returned null (UI thread only). */
        static String rejectReason;

        private static View navigationInput(View root, int[] rootLocation, int[] inputLocation) {
            View input = navigationInputOrNull(root, rootLocation, inputLocation);
            if (input != null) rejectReason = null;
            return input;
        }

        private static View navigationInputOrNull(View root, int[] rootLocation, int[] inputLocation) {
            if (root == null || !KEYBOARD_ROOT_TAG.equals(root.getTag())) {
                rejectReason = "not the docked keyboard root";
                return null;
            }
            android.view.ViewParent parent = root.getParent();
            while (parent instanceof View view) {
                if (view.getClass().getName().equals(
                        "com.google.android.libraries.inputmethod.inputview.InputView")) {
                    int padding = view.getPaddingBottom();
                    if (padding <= 0 || padding >= view.getHeight() || view.getBackground() != null) {
                        rejectReason = "InputView padding=" + padding + " height=" + view.getHeight()
                                + " background=" + (view.getBackground() != null);
                        return null;
                    }
                    root.getLocationInWindow(rootLocation);
                    view.getLocationInWindow(inputLocation);
                    // One-handed and other narrow panels sit inside the full-width strip.
                    int left = rootLocation[0] - inputLocation[0];
                    if (left < 0 || left + root.getWidth() > view.getWidth()) {
                        rejectReason = "root outside InputView: left=" + left
                                + " width=" + root.getWidth() + "/" + view.getWidth();
                        return null;
                    }
                    if (rootLocation[1] - inputLocation[1] + root.getHeight()
                            != view.getHeight() - padding) {
                        rejectReason = "root not adjacent: rootY=" + rootLocation[1]
                                + " inputY=" + inputLocation[1] + " rootH=" + root.getHeight()
                                + " inputH=" + view.getHeight() + " padding=" + padding;
                        return null;
                    }
                    // Do not place an overlay over OEM navigation controls inside this View.
                    android.view.ViewGroup group = (android.view.ViewGroup) view;
                    for (int i = 0; i < group.getChildCount(); i++) {
                        View child = group.getChildAt(i);
                        if (child.getVisibility() == View.VISIBLE && child.getHeight() > 0
                                && child.getBottom() > view.getHeight() - padding) {
                            rejectReason = "child in nav padding: " + child.getClass().getName()
                                    + " bottom=" + child.getBottom();
                            return null;
                        }
                    }
                    return view;
                }
                parent = view.getParent();
            }
            rejectReason = "no InputView ancestor";
            return null;
        }

        /** True when a docked keyboard's strip is the system-drawn Window navigation color. */
        static boolean usesWindowStrip(View root) {
            if (Build.VERSION.SDK_INT >= STOCK_STRIP_SDK || root == null
                    || !KEYBOARD_ROOT_TAG.equals(root.getTag())) {
                return false;
            }
            android.view.ViewParent parent = root.getParent();
            while (parent instanceof View view) {
                if (view.getClass().getName().equals(
                        "com.google.android.libraries.inputmethod.inputview.InputView")) {
                    return view.getPaddingBottom() == 0;
                }
                parent = view.getParent();
            }
            return false;
        }

        void clear() {
            View target = input;
            LayerDrawable oldSurface = surface;
            Drawable oldBlur = blur;
            boolean restoreWillNotDraw = originalWillNotDraw;
            input = null;
            windowToken = null;
            source = null;
            tint = null;
            blur = null;
            surface = null;
            color = null;
            drawableState = null;
            if (target != null) {
                cleanupStep(() -> {
                    if (oldSurface != null) target.getOverlay().remove(oldSurface);
                });
                cleanupStep(() -> target.setWillNotDraw(restoreWillNotDraw));
                cleanupStep(target::invalidate);
            }
            if (oldBlur != null) cleanupStep(() -> oldBlur.setVisible(false, false));
        }
    }

    private static final class State {
        final NavigationSurface navigation = new NavigationSurface();
        final Drawable originalBackground;
        final int originalWidth;
        final int originalHeight;
        final int originalGravity;
        boolean applied;
        boolean settingsLoaded;
        boolean navigationEnabled = true;
        boolean navigationJoined;
        int radiusPx;
        boolean frostedEnabled;
        int customOpacity;
        int customKeyOpacity = -1;
        int navPaddingPercent = 100;
        boolean gpuKeepAlive;
        int gpuKeepAliveFps = GboardFrostedGlassSettings.DEFAULT_GPU_KEEPALIVE_FPS;
        boolean gpuKeepAliveIdleCutback = GboardFrostedGlassSettings.DEFAULT_GPU_KEEPALIVE_IDLE_CUTBACK;
        long lastUiActivityAt;
        boolean gpuIdlePaused;
        int pinnedSurfaceFps = -1;
        Surface pinnedSurface;
        PowerManager powerManager;
        long lastPowerCheckAt;
        boolean cachedInteractive = true;
        boolean cachedPowerSave;
        int localRadiusPx;
        GboardFrostedGlassShape localShape;
        GboardFrostedGlassShape windowShape;
        View windowBlurRoot;
        int windowRadiusPx;
        View localRenderRoot;
        ViewTreeObserver preDrawTree;
        ViewTreeObserver.OnPreDrawListener preDrawObserver;
        View localBlurView;
        Object localRenderNode;
        Object localBlurDrawable;
        Object localBlurWindowToken;
        Drawable localOriginalBackground;
        Drawable localCombinedBackground;
        boolean windowBackgroundChanged;
        boolean windowBlurApplied;
        Drawable originalWindowBackground;
        final Map<View, LayoutSnapshot> originalLayouts = new IdentityHashMap<>();
        View observedDecor;
        final Map<Drawable, SurfaceAlpha> originalSurfaceAlphas = new IdentityHashMap<>();
        final Map<Drawable, SurfaceAlpha> originalKeyAlphas = new IdentityHashMap<>();
        final Map<android.widget.TextView, ColorStateList> originalCandidateTextColors = new IdentityHashMap<>();
        final Map<android.widget.TextView, CharSequence> originalCandidateTexts = new IdentityHashMap<>();
        final Map<ViewGroup, Boolean> observedContainers = new IdentityHashMap<>();
        View.OnLayoutChangeListener containerLayoutListener;
        final Map<View, InputPaddingSnapshot> originalInputPaddings = new IdentityHashMap<>();
        boolean paddingRelayoutPending;
        int paddingRelayoutDepth;
        // Pixel IME window height while bottom padding is scaled. -1 = unlocked WRAP_CONTENT.
        // Never pin InputView/inputArea height — an early lock before layout can crush the
        // keyboard to padding-sized pixels and make it appear gone (u32.16 regression).
        int lockedImeHeight = -1;
        // InputView content height (excludes padding) at the last lock — detects real
        // candidate/composition size changes that should update the locked frame.
        int lockedContentHeight = -1;
        // Sticky app-visible IME coverage (decorHeight - contentTopInsets). Survives a
        // failed window.setLayout and is what afterComputeInsets clamps to — ViewRoot
        // computes insets BEFORE pre-draw can restore scaled padding, so this must not
        // depend on the current layout pass looking "settled".
        int lockedAppImeCoverage = -1;
        // False until InputView has measured at or below lockedImeHeight after a lock.
        // Prevents a stale pre-relayout tall measure from looking like content growth
        // (padding shrinks first; height catches up on the next layout pass).
        boolean imeLayoutSettled;
        boolean floatingActive;
        View gpuKeepAliveView;
        boolean gpuSurfaceReady;
        Runnable gpuKeepAliveTick;
        View gpuKeepAliveHost;
        long layoutGeneration;
        boolean decorLayoutObserverInstalled;
        View.OnLayoutChangeListener decorLayoutObserver;
        long settingsLoadedAt;
        // Set by the last apply pass; a layout schedules fallbacks only while not ready.
        boolean ready;
        Runnable fallback;
        View fallbackHost;
        boolean blurCommitPending;
        Runnable blurCommitRedraw;
        View blurCommitRedrawHost;
        // Apply-pass bookkeeping: each pre-draw/show/layout fallback is one pass.
        long pass;
        boolean structureDirty = true;
        long structurePass = -1;
        long targetsPass = -1;
        final List<Target> targets = new ArrayList<>();
        View targetsRoot;
        int targetsRootChildCount = -1;
        View rootCache;
        Object rootCacheTag;
        long navPass = -1;
        View navRoot;
        Drawable navOriginal;
        View navInput;
        Drawable navTint;
        // null: not yet reconciled with the Window navigation styling in this session.
        Boolean seamlessGlass;
        // >= 0: the Window navigation color carries this alpha instead of an overlay strip.
        int seamlessWindowAlpha = -1;
        boolean blurDrawFailureCounted;
        String navReason = "";
        boolean hiding;
        Runnable hideRestore;
        View hideRestoreHost;
        final int[] location = new int[2];
        final int[] inputLocation = new int[2];

        State(Window window) {
            WindowManager.LayoutParams attributes = window.getAttributes();
            originalBackground = window.getDecorView() == null
                    ? null : window.getDecorView().getBackground();
            originalWidth = attributes == null
                    ? WindowManager.LayoutParams.MATCH_PARENT : attributes.width;
            originalHeight = attributes == null
                    ? WindowManager.LayoutParams.MATCH_PARENT : attributes.height;
            originalGravity = attributes == null ? Gravity.NO_GRAVITY : attributes.gravity;
        }
    }

    private static void restoreKeyboardLayout(State state) {
        for (Map.Entry<View, LayoutSnapshot> entry : state.originalLayouts.entrySet()) {
            View view = entry.getKey();
            LayoutSnapshot snapshot = entry.getValue();
            cleanupStep(() -> {
                ViewGroup.LayoutParams params = view.getLayoutParams();
                if (params == null) return;
                params.height = snapshot.height;
                if (params instanceof android.widget.FrameLayout.LayoutParams frame
                        && snapshot.frameGravity != null) {
                    frame.gravity = snapshot.frameGravity;
                }
                view.setLayoutParams(params);
            });
        }
        state.originalLayouts.clear();
    }

    private static final class LayoutSnapshot {
        final int height;
        final Integer frameGravity;

        LayoutSnapshot(View view) {
            ViewGroup.LayoutParams params = view.getLayoutParams();
            height = params == null ? ViewGroup.LayoutParams.WRAP_CONTENT : params.height;
            frameGravity = params instanceof android.widget.FrameLayout.LayoutParams frame
                    ? frame.gravity : null;
        }
    }

    private static final class InputPaddingSnapshot {
        int stockBottom;
        int lastAppliedBottom = -1;

        InputPaddingSnapshot(int stockBottom) {
            this.stockBottom = stockBottom;
        }
    }

    /**
     * Scales Gboard's stock InputView bottom inset by the user percent.
     * Visible for tests.
     */
    static int scaleNavPaddingBottom(int stockBottom, int percent) {
        if (stockBottom <= 0 || percent >= 100) return Math.max(0, stockBottom);
        if (percent <= 0) return 0;
        return Math.round(stockBottom * (percent / 100f));
    }

    /**
     * Called from the InputView {@code setPadding}/{@code setPaddingRelative} override before
     * {@code super}. Rewrites stock bottom padding to the scaled value so measure/layout never
     * observe the tall interim that flashes {@code Type.ime()} to Gemini on API 14+.
     * <p>
     * u32.22: the good open path (jump fixed, keyboard stable) always used one shared
     * {@link InputPaddingSnapshot} with real stock. The bad path created an orphan write
     * snapshot, then apply seeded a <em>second</em> snap from already-scaled
     * {@code getPaddingBottom()} and ratcheted toward 0. Force the good path: always scale
     * when percent &lt; 100, always share one snap (adopt orphan into {@link State} when it
     * appears), never downward-ratchet stock from a scaled echo.
     * Visible for tests.
     */
    public static int filterInputViewBottomPadding(Object viewObj, int bottom) {
        if (!(viewObj instanceof View view) || bottom < 0) {
            return bottom;
        }
        if (Boolean.TRUE.equals(RESTORING_INPUT_PADDING.get())) {
            return bottom;
        }
        int percent = navPaddingPercentFor(view);
        if (percent >= 100) {
            return bottom;
        }
        InputPaddingSnapshot snap = paddingSnapshotForWrite(view, bottom);
        int expectedScaled = scaleNavPaddingBottom(snap.stockBottom, percent);
        if (bottom != snap.lastAppliedBottom) {
            // External write. Ignore our own scaled echo. Refuse downward stock ratchets
            // unless the candidate is clearly a real stock refresh above the scaled target.
            if (bottom != expectedScaled
                    && (snap.lastAppliedBottom < 0
                    || bottom >= snap.stockBottom
                    || bottom > expectedScaled)) {
                snap.stockBottom = bottom;
                expectedScaled = scaleNavPaddingBottom(snap.stockBottom, percent);
            }
        }
        snap.lastAppliedBottom = expectedScaled;
        return expectedScaled;
    }

    private static int navPaddingPercentFor(View view) {
        Window window = resolvePaddingWindow(view);
        if (window != null) {
            State state;
            synchronized (STATES) {
                state = STATES.get(window);
            }
            if (state != null) {
                if (state.floatingActive) {
                    return 100;
                }
                if (state.settingsLoaded) {
                    return state.navPaddingPercent;
                }
            }
        }
        try {
            return GboardFrostedGlassSettingsRuntime.navPaddingPercent();
        } catch (Throwable ignored) {
            return GboardFrostedGlassSettings.DEFAULT_NAV_PADDING_PERCENT;
        }
    }

    /**
     * One shared padding baseline for filter + apply. Adopts an early-inflate orphan into
     * {@link State} when the window binds so apply never re-seeds stock from scaled padding.
     */
    private static InputPaddingSnapshot paddingSnapshotForWrite(View view, int incomingBottom) {
        Window window = resolvePaddingWindow(view);
        if (window != null) {
            PADDING_VIEWS.put(view, window);
            State state;
            synchronized (STATES) {
                state = STATES.get(window);
            }
            if (state != null) {
                InputPaddingSnapshot existing = state.originalInputPaddings.get(view);
                if (existing != null) {
                    PADDING_WRITE_SNAPSHOTS.put(view, existing);
                    return existing;
                }
                InputPaddingSnapshot orphan = PADDING_WRITE_SNAPSHOTS.get(view);
                if (orphan != null) {
                    state.originalInputPaddings.put(view, orphan);
                    return orphan;
                }
                InputPaddingSnapshot created =
                        new InputPaddingSnapshot(Math.max(0, incomingBottom));
                state.originalInputPaddings.put(view, created);
                PADDING_WRITE_SNAPSHOTS.put(view, created);
                return created;
            }
        }
        InputPaddingSnapshot fallback = PADDING_WRITE_SNAPSHOTS.get(view);
        if (fallback != null) {
            return fallback;
        }
        fallback = new InputPaddingSnapshot(Math.max(0, incomingBottom));
        PADDING_WRITE_SNAPSHOTS.put(view, fallback);
        return fallback;
    }

    private static Window resolvePaddingWindow(View view) {
        if (view == null) return null;
        Window mapped = PADDING_VIEWS.get(view);
        if (mapped != null) return mapped;
        return windowFromView(view);
    }

    private static Window windowFromView(View view) {
        if (view == null) return null;
        try {
            Context context = view.getContext();
            while (context instanceof ContextWrapper wrapper) {
                if (context instanceof InputMethodService service) {
                    return windowOf(service);
                }
                Context base = wrapper.getBaseContext();
                if (base == context) break;
                context = base;
            }
            InputMethodService active = activeService.get();
            if (active != null) {
                return windowOf(active);
            }
        } catch (Throwable ignored) {
            // Best-effort window resolution for the padding filter.
        }
        return null;
    }

    /**
     * Height change implied by moving InputView bottom padding from {@code fromBottom} to
     * {@code toBottom} under WRAP_CONTENT. Visible for tests.
     */
    static int imeHeightDeltaForPadding(int fromBottom, int toBottom) {
        return fromBottom - toBottom;
    }

    /**
     * contentTopInsets / visibleTopInsets relative to the IME window top that keep the
     * app-visible IME coverage at {@code lockedCoverage} even if the window briefly lays
     * out taller. Visible for tests.
     */
    static int clampedContentTopInsets(int decorHeight, int lockedCoverage, int reportedTop) {
        if (decorHeight <= 0 || lockedCoverage <= 0) return reportedTop;
        int coverage = Math.min(lockedCoverage, decorHeight);
        int minTop = Math.max(0, decorHeight - coverage);
        return Math.max(reportedTop, minTop);
    }

    /**
     * Clamps {@link InputMethodService.Insets} after stock computation so apps (Gemini) never
     * observe a stock-padding interim coverage taller than the locked scaled frame.
     */
    public static void afterComputeInsets(Object service, Object insets) {
        if (!(service instanceof InputMethodService ime)
                || !(insets instanceof InputMethodService.Insets out)) {
            return;
        }
        Window window = windowOf(ime);
        if (window == null) return;
        State state;
        synchronized (STATES) {
            state = STATES.get(window);
        }
        clampInsetsForState(window, state, out);
    }

    /** Visible for tests. */
    static void clampInsetsForState(Window window, State state, InputMethodService.Insets out) {
        if (window == null || state == null || out == null
                || state.floatingActive || state.navPaddingPercent >= 100) {
            return;
        }
        int coverage = state.lockedAppImeCoverage >= MIN_LOCKABLE_IME_HEIGHT_PX
                ? state.lockedAppImeCoverage
                : state.lockedImeHeight;
        if (coverage < MIN_LOCKABLE_IME_HEIGHT_PX) return;
        // API 14+ Type.ime() ignores contentTopInsets and uses the window frame. If WRAP_CONTENT
        // leaked, repair attrs now so the next relayout publishes the locked frame. Still clamp
        // insets for API 13 (source frame inset by given content insets) and soft-input paths.
        reassertLockedImeHeightIfAttrsDrifted(window, state);
        View decor = window.getDecorView();
        int decorHeight = decor != null ? decor.getHeight() : 0;
        if (decorHeight <= 0) {
            WindowManager.LayoutParams attrs = window.getAttributes();
            if (attrs != null && attrs.height > 0) decorHeight = attrs.height;
        }
        // Prefer the sticky coverage as a decor stand-in when layout has not published a
        // height yet — still better than skipping the clamp and flashing stock coverage.
        if (decorHeight < MIN_LOCKABLE_IME_HEIGHT_PX) {
            decorHeight = coverage;
        }
        if (decorHeight < MIN_LOCKABLE_IME_HEIGHT_PX) return;
        // Force the exact locked coverage (not only a floor). A stock-padding interim can
        // briefly report contentTopInsets=0 inside a tall frame; max(reported, minTop) still
        // yields the lock, and exact assignment keeps content/visible tops consistent.
        int lockedTop = clampedContentTopInsets(decorHeight, coverage, 0);
        out.contentTopInsets = Math.max(out.contentTopInsets, lockedTop);
        out.visibleTopInsets = Math.max(out.visibleTopInsets, lockedTop);
    }

    private static void applyInputBottomPadding(Window window, View root, State state) {
        if (state.navPaddingPercent >= 100) {
            restoreInputPaddings(window, state);
            return;
        }
        View inputView = findAncestorInputView(root);
        if (inputView == null) return;
        applyInputBottomPaddingTo(window, inputView, state);
    }

    /**
     * Re-scales InputView bottom padding. Returns true when padding was changed so the
     * decor pre-draw can cancel once and relayout before draw (no stock-padding flash).
     */
    private static boolean applyInputBottomPaddingTo(Window window, View inputView, State state) {
        if (window != null) {
            PADDING_VIEWS.put(inputView, window);
        }
        int curBottom = inputView.getPaddingBottom();
        InputPaddingSnapshot snap = state.originalInputPaddings.get(inputView);
        if (snap == null) {
            // Prefer a filter-owned snap when present; never invent stock from a value that is
            // already the scaled target of a write-snapshot (u32.21 open-race ratchet).
            InputPaddingSnapshot writeSnap = PADDING_WRITE_SNAPSHOTS.get(inputView);
            if (writeSnap != null) {
                snap = writeSnap;
            } else {
                snap = new InputPaddingSnapshot(curBottom);
            }
            state.originalInputPaddings.put(inputView, snap);
            PADDING_WRITE_SNAPSHOTS.put(inputView, snap);
        } else if (curBottom != snap.lastAppliedBottom) {
            int expectedScaled = scaleNavPaddingBottom(snap.stockBottom, state.navPaddingPercent);
            // Gboard refreshed the inset. Ignore a desynced read of our own scaled value so
            // stockBottom cannot ratchet downward across candidate/composition layouts.
            if (curBottom != expectedScaled
                    && (snap.lastAppliedBottom < 0
                    || curBottom >= snap.stockBottom
                    || curBottom > expectedScaled)) {
                snap.stockBottom = curBottom;
            }
        }
        int targetBottom = scaleNavPaddingBottom(snap.stockBottom, state.navPaddingPercent);
        snap.lastAppliedBottom = targetBottom;
        if (curBottom != targetBottom) {
            int paddingDelta = imeHeightDeltaForPadding(curBottom, targetBottom);
            int measuredHeight = inputView.getHeight();
            boolean alreadyLocked = state.lockedImeHeight >= MIN_LOCKABLE_IME_HEIGHT_PX
                    || state.lockedAppImeCoverage >= MIN_LOCKABLE_IME_HEIGHT_PX;
            // Hold the locked window height BEFORE setPadding requestLayout so a stock rewrite
            // cannot schedule a WRAP_CONTENT-sized relayout ahead of our lock (API 14+ Type.ime
            // is the window frame). Still never pin InputView height.
            if (alreadyLocked) {
                reassertLockedImeHeight(window, state);
            }
            // Initial lock may record content from the pre-scale measure. Once locked, a
            // stock rewrite + stale measure must NOT be treated as content shrink (u32.18
            // ratchet → keyboard disappears) — pass -1 so sync only reasserts.
            int contentNow = (!alreadyLocked && measuredHeight > 0)
                    ? Math.max(0, measuredHeight - inputView.getPaddingTop() - curBottom)
                    : -1;
            inputView.setPadding(
                    inputView.getPaddingLeft(),
                    inputView.getPaddingTop(),
                    inputView.getPaddingRight(),
                    targetBottom);
            state.structureDirty = true;
            // Only lock the window after a real measure. Pinning InputView / locking from
            // height==0 crushed the IME to padding-sized pixels (keyboard "gone" on u32.16).
            syncImeHeightWithPaddingDelta(
                    window, state, paddingDelta, contentNow, inputView, targetBottom);
            state.paddingRelayoutPending = true;
            return true;
        }
        reassertLockedImeHeight(window, state);
        return false;
    }

    /**
     * When bottom padding changes under an unlocked WRAP_CONTENT window, move the window
     * height by the same delta and lock it — but only once we have a plausible measured
     * frame. When already locked, re-assert (never WRAP_CONTENT-unlock). Padding-rewrite
     * callers must pass {@code contentNow = -1} so a stale measure cannot ratchet the lock.
     */
    private static void syncImeHeightWithPaddingDelta(Window window, State state,
            int paddingDelta, int contentNow, View inputView, int targetBottom) {
        if (window == null || state.floatingActive) return;
        if (state.lockedImeHeight >= MIN_LOCKABLE_IME_HEIGHT_PX
                || state.lockedAppImeCoverage >= MIN_LOCKABLE_IME_HEIGHT_PX) {
            // Already locked: only reassert. Content resizes are handled in reconcile after
            // layout settles — not during padding apply.
            reassertLockedImeHeight(window, state);
            return;
        }
        if (paddingDelta == 0) return;
        View decor = window.getDecorView();
        int currentHeight = decor != null ? decor.getHeight() : 0;
        if (currentHeight < MIN_LOCKABLE_IME_HEIGHT_PX) return;
        int targetHeight;
        if (contentNow >= 0 && inputView != null && inputView.getHeight() > 0) {
            int chromeHeight = Math.max(0, currentHeight - inputView.getHeight());
            targetHeight = chromeHeight + contentNow + inputView.getPaddingTop() + targetBottom;
        } else {
            targetHeight = currentHeight - paddingDelta;
        }
        if (targetHeight < MIN_LOCKABLE_IME_HEIGHT_PX) return;
        if (contentNow >= 0) state.lockedContentHeight = contentNow;
        lockImeHeight(window, state, targetHeight);
    }

    /**
     * Reassert only when {@link WindowManager.LayoutParams#height} drifted from the lock
     * (typically WRAP_CONTENT after {@code onConfigureWindow}). Visible for tests.
     */
    static void reassertLockedImeHeightIfAttrsDrifted(Window window, State state) {
        if (window == null || state == null
                || state.floatingActive || state.navPaddingPercent >= 100) {
            return;
        }
        int height = state.lockedImeHeight >= MIN_LOCKABLE_IME_HEIGHT_PX
                ? state.lockedImeHeight
                : state.lockedAppImeCoverage;
        if (height < MIN_LOCKABLE_IME_HEIGHT_PX) return;
        try {
            WindowManager.LayoutParams attrs = window.getAttributes();
            if (attrs != null && attrs.height == height) return;
        } catch (Throwable ignored) {
            return;
        }
        reassertLockedImeHeight(window, state);
    }

    private static void reassertLockedImeHeight(Window window, State state) {
        if (window == null || state == null
                || state.floatingActive || state.navPaddingPercent >= 100) {
            return;
        }
        int height = state.lockedImeHeight >= MIN_LOCKABLE_IME_HEIGHT_PX
                ? state.lockedImeHeight
                : state.lockedAppImeCoverage;
        if (height < MIN_LOCKABLE_IME_HEIGHT_PX) return;
        if (state.lockedImeHeight < MIN_LOCKABLE_IME_HEIGHT_PX) {
            state.lockedImeHeight = height;
        }
        if (state.lockedAppImeCoverage < MIN_LOCKABLE_IME_HEIGHT_PX) {
            state.lockedAppImeCoverage = height;
        }
        applyLockedWindowHeight(window, height);
    }

    /**
     * Writes the locked pixel height into window attrs. Prefers {@link WindowManager#updateViewLayout}
     * when the decor is attached so WRAP_CONTENT cannot win a coalesced relayout. Never touches
     * InputView LayoutParams.
     */
    private static void applyLockedWindowHeight(Window window, int heightPx) {
        if (window == null || heightPx < MIN_LOCKABLE_IME_HEIGHT_PX) return;
        try {
            WindowManager.LayoutParams attrs = window.getAttributes();
            if (attrs == null) {
                window.setLayout(WindowManager.LayoutParams.MATCH_PARENT, heightPx);
                return;
            }
            if (attrs.height == heightPx && attrs.width == WindowManager.LayoutParams.MATCH_PARENT) {
                return;
            }
            attrs.width = WindowManager.LayoutParams.MATCH_PARENT;
            attrs.height = heightPx;
            View decor = window.getDecorView();
            if (decor != null && decor.isAttachedToWindow()) {
                WindowManager wm = window.getWindowManager();
                if (wm != null) {
                    wm.updateViewLayout(decor, attrs);
                    return;
                }
            }
            window.setAttributes(attrs);
        } catch (Throwable ignored) {
            try {
                window.setLayout(WindowManager.LayoutParams.MATCH_PARENT, heightPx);
            } catch (Throwable ignored2) {
                // Keep lockedImeHeight + lockedAppImeCoverage for inset clamp / later reassert.
            }
        }
    }

    private static void lockImeHeight(Window window, State state, int heightPx) {
        if (window == null || state == null || heightPx < MIN_LOCKABLE_IME_HEIGHT_PX) return;
        if (state.lockedImeHeight != heightPx) state.imeLayoutSettled = false;
        state.lockedImeHeight = heightPx;
        // Sticky coverage may grow freely; shrinking is only allowed through unlock or a
        // settled reconcile (callers that need shrink set coverage explicitly there).
        if (state.lockedAppImeCoverage < MIN_LOCKABLE_IME_HEIGHT_PX
                || heightPx > state.lockedAppImeCoverage) {
            state.lockedAppImeCoverage = heightPx;
        }
        applyLockedWindowHeight(window, heightPx);
    }

    private static void unlockImeHeight(Window window, State state) {
        if (state == null) return;
        boolean hadLock = state.lockedImeHeight > 0 || state.lockedAppImeCoverage > 0;
        state.lockedImeHeight = -1;
        state.lockedContentHeight = -1;
        state.lockedAppImeCoverage = -1;
        state.imeLayoutSettled = false;
        if (!hadLock || window == null) return;
        try {
            window.setLayout(WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.WRAP_CONTENT);
        } catch (Throwable ignored) {
            // Best-effort restore to WRAP_CONTENT.
        }
    }

    /**
     * After a stable scaled-padding frame, pin the IME window height. Real content resizes
     * update the pin in place — never unlock to WRAP_CONTENT, and never pin InputView.
     */
    private static void reconcileLockedImeHeight(Window window, State state) {
        if (window == null || state == null
                || state.floatingActive || state.navPaddingPercent >= 100) {
            unlockImeHeight(window, state);
            return;
        }
        View decor = window.getDecorView();
        if (decor == null) return;
        View root = resolveKeyboardRoot(decor, state);
        if (!isDockedKeyboardRoot(root)) {
            state.floatingActive = true;
            unlockImeHeight(window, state);
            return;
        }
        if (state.paddingRelayoutPending) return;
        View inputView = findAncestorInputView(root);
        if (inputView == null) {
            reassertLockedImeHeight(window, state);
            return;
        }
        int expectedScaled = 0;
        InputPaddingSnapshot snap = state.originalInputPaddings.get(inputView);
        if (snap != null) {
            expectedScaled = scaleNavPaddingBottom(snap.stockBottom, state.navPaddingPercent);
        }
        if (snap != null && inputView.getPaddingBottom() != expectedScaled) {
            reassertLockedImeHeight(window, state);
            return;
        }
        int measured = inputView.getHeight();
        if (measured < MIN_LOCKABLE_IME_HEIGHT_PX) {
            reassertLockedImeHeight(window, state);
            return;
        }
        if (state.lockedImeHeight >= MIN_LOCKABLE_IME_HEIGHT_PX) {
            if (measured <= state.lockedImeHeight) {
                state.imeLayoutSettled = true;
            } else if (!state.imeLayoutSettled) {
                // Padding already scaled but layout has not shrunk yet — do not treat the
                // leftover tall measure as candidate/content growth that inflates the lock.
                reassertLockedImeHeight(window, state);
                return;
            }
            int contentHeight = Math.max(0,
                    measured - inputView.getPaddingTop() - inputView.getPaddingBottom());
            if (state.lockedContentHeight >= 0 && contentHeight != state.lockedContentHeight
                    && state.imeLayoutSettled) {
                int delta = contentHeight - state.lockedContentHeight;
                state.lockedContentHeight = contentHeight;
                int newHeight = Math.max(MIN_LOCKABLE_IME_HEIGHT_PX,
                        state.lockedImeHeight + delta);
                lockImeHeight(window, state, newHeight);
                // Settled content shrink must move sticky coverage too (lockImeHeight alone
                // will not shrink it — that guard stops the u32.18 padding ratchet).
                state.lockedAppImeCoverage = newHeight;
                return;
            }
            state.lockedContentHeight = contentHeight;
            reassertLockedImeHeight(window, state);
            return;
        }
        int contentHeight = Math.max(0,
                measured - inputView.getPaddingTop() - inputView.getPaddingBottom());
        state.lockedContentHeight = contentHeight;
        int frameHeight = decor.getHeight();
        if (frameHeight < MIN_LOCKABLE_IME_HEIGHT_PX) {
            frameHeight = measured;
        }
        if (frameHeight < MIN_LOCKABLE_IME_HEIGHT_PX) return;
        lockImeHeight(window, state, frameHeight);
    }

    private static void restoreInputPaddings(Window window, State state) {
        unlockImeHeight(window, state);
        if (state.originalInputPaddings.isEmpty()) {
            state.paddingRelayoutPending = false;
            state.paddingRelayoutDepth = 0;
            return;
        }
        boolean restored = false;
        RESTORING_INPUT_PADDING.set(Boolean.TRUE);
        try {
            for (Map.Entry<View, InputPaddingSnapshot> entry
                    : state.originalInputPaddings.entrySet()) {
                View view = entry.getKey();
                InputPaddingSnapshot snap = entry.getValue();
                PADDING_WRITE_SNAPSHOTS.remove(view);
                if (view.getPaddingBottom() != snap.stockBottom) {
                    view.setPadding(
                            view.getPaddingLeft(),
                            view.getPaddingTop(),
                            view.getPaddingRight(),
                            snap.stockBottom);
                    restored = true;
                }
            }
        } finally {
            RESTORING_INPUT_PADDING.set(Boolean.FALSE);
        }
        state.originalInputPaddings.clear();
        if (restored) {
            state.structureDirty = true;
            state.paddingRelayoutPending = true;
        } else {
            state.paddingRelayoutPending = false;
            state.paddingRelayoutDepth = 0;
        }
    }

    private static View findAncestorInputView(View root) {
        if (root == null) return null;
        android.view.ViewParent parent = root.getParent();
        while (parent instanceof View view) {
            if ("com.google.android.libraries.inputmethod.inputview.InputView"
                    .equals(view.getClass().getName())) {
                return view;
            }
            parent = view.getParent();
        }
        return null;
    }

    static int computeKeepAliveFps(
            int targetFps, boolean idleCutback, long idleMs, boolean powerSave, int radiusPx) {
        if (radiusPx <= 0) return 0;
        int clamped = Math.max(GboardFrostedGlassSettings.MIN_GPU_KEEPALIVE_FPS,
                Math.min(GboardFrostedGlassSettings.MAX_GPU_KEEPALIVE_FPS, targetFps));
        if (!idleCutback) {
            return powerSave ? Math.min(clamped, 15) : clamped;
        }
        long stepDownMs = powerSave ? 400L : 800L;
        long pauseMs = powerSave ? 1200L : 2500L;
        if (idleMs >= pauseMs) return 0;
        if (idleMs >= stepDownMs) {
            int halved = Math.max(4, clamped / 2);
            int cap = powerSave ? 10 : 14;
            return Math.max(1, Math.min(clamped, Math.min(cap, halved)));
        }
        return powerSave ? Math.min(clamped, 12) : clamped;
    }

    private static void refreshPowerState(Context context, State state, long now) {
        if (context == null || (state.lastPowerCheckAt != 0L && now - state.lastPowerCheckAt < 1000L)) {
            return;
        }
        state.lastPowerCheckAt = now;
        try {
            if (state.powerManager == null) {
                state.powerManager = context.getSystemService(PowerManager.class);
            }
            if (state.powerManager != null) {
                state.cachedInteractive = state.powerManager.isInteractive();
                state.cachedPowerSave = state.powerManager.isPowerSaveMode();
            }
        } catch (Throwable ignored) {
            state.cachedInteractive = true;
            state.cachedPowerSave = false;
        }
    }

    private static void updateGpuKeepAlive(View decor, State state) {
        if (!state.gpuKeepAlive || !state.applied || state.hiding
                || state.radiusPx <= 0 || decor == null) {
            stopGpuKeepAlive(state);
            return;
        }
        if (state.lastUiActivityAt == 0L) {
            state.lastUiActivityAt = SystemClock.uptimeMillis();
        }
        if (state.gpuKeepAliveTick != null) return;
        state.gpuIdlePaused = false;
        if (state.gpuKeepAliveView == null && decor instanceof ViewGroup group) {
            SurfaceView sv = new SurfaceView(decor.getContext());
            sv.setZOrderOnTop(false);
            sv.setZOrderMediaOverlay(false);
            sv.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            sv.setClickable(false);
            sv.setFocusable(false);
            sv.getHolder().setFormat(PixelFormat.TRANSLUCENT);
            sv.getHolder().addCallback(new SurfaceHolder.Callback() {
                @Override public void surfaceCreated(SurfaceHolder holder) {
                    state.gpuSurfaceReady = true;
                    int initialFps = state.gpuIdlePaused ? 0 : state.gpuKeepAliveFps;
                    updateSurfaceFrameRate(state, holder.getSurface(), initialFps);
                }
                @Override public void surfaceChanged(SurfaceHolder holder, int f, int w, int h) {
                    state.gpuSurfaceReady = true;
                }
                @Override public void surfaceDestroyed(SurfaceHolder holder) {
                    state.gpuSurfaceReady = false;
                    state.pinnedSurface = null;
                    state.pinnedSurfaceFps = -1;
                }
            });
            group.addView(sv, 0, new ViewGroup.LayoutParams(1, 1));
            state.gpuKeepAliveView = sv;
        }
        final boolean[] flip = new boolean[1];
        Runnable[] slot = new Runnable[1];
        Runnable tick = () -> cleanupStep(() -> {
            if (state.gpuKeepAliveTick != slot[0]) return;
            if (!state.gpuKeepAlive || !state.applied || state.hiding || state.radiusPx <= 0
                    || !decor.isAttachedToWindow()
                    || decor.getWindowVisibility() != View.VISIBLE
                    || !decor.isShown()) {
                stopGpuKeepAlive(state);
                return;
            }
            long now = SystemClock.uptimeMillis();
            refreshPowerState(decor.getContext(), state, now);
            if (!state.cachedInteractive) {
                stopGpuKeepAlive(state);
                return;
            }
            long idleMs = Math.max(0L, now - state.lastUiActivityAt);
            int effectiveFps = computeKeepAliveFps(
                    state.gpuKeepAliveFps,
                    state.gpuKeepAliveIdleCutback,
                    idleMs,
                    state.cachedPowerSave,
                    state.radiusPx);
            if (effectiveFps <= 0) {
                state.gpuKeepAliveTick = null;
                state.gpuKeepAliveHost = null;
                state.gpuIdlePaused = true;
                if (state.gpuKeepAliveView instanceof SurfaceView sv && state.gpuSurfaceReady) {
                    try {
                        updateSurfaceFrameRate(state, sv.getHolder().getSurface(), 0);
                        Canvas canvas = sv.getHolder().lockCanvas();
                        if (canvas != null) {
                            try {
                                canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR);
                            } finally {
                                sv.getHolder().unlockCanvasAndPost(canvas);
                            }
                        }
                    } catch (Throwable ignored) {
                        state.gpuSurfaceReady = false;
                    }
                }
                return;
            }
            flip[0] = !flip[0];
            if (state.gpuKeepAliveView instanceof SurfaceView sv && state.gpuSurfaceReady) {
                try {
                    updateSurfaceFrameRate(state, sv.getHolder().getSurface(), effectiveFps);
                    Canvas canvas = sv.getHolder().lockCanvas();
                    if (canvas != null) {
                        try {
                            canvas.drawColor(Color.argb(1, flip[0] ? 1 : 2, 0, 0), PorterDuff.Mode.SRC);
                        } finally {
                            sv.getHolder().unlockCanvasAndPost(canvas);
                        }
                    }
                } catch (Throwable ignored) {
                    state.gpuSurfaceReady = false;
                }
            }
            if (effectiveFps >= 110) {
                decor.postOnAnimation(slot[0]);
            } else {
                long delayMs = Math.max(8L, Math.round(1000.0 / effectiveFps));
                decor.postOnAnimationDelayed(slot[0], delayMs);
            }
        });
        slot[0] = tick;
        state.gpuKeepAliveTick = tick;
        state.gpuKeepAliveHost = decor;
        decor.postOnAnimation(tick);
    }

    private static void updateSurfaceFrameRate(State state, Surface surface, int targetFps) {
        if (surface == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return;
        if (state.pinnedSurface == surface && state.pinnedSurfaceFps == targetFps) return;
        state.pinnedSurface = surface;
        state.pinnedSurfaceFps = targetFps;
        int compat = targetFps >= 120 ? 1 : 0;
        int strategy = targetFps >= 120 ? 1 : 0;
        float rate = targetFps <= 0 ? 0f : (float) targetFps;
        try {
            Method m = Surface.class.getMethod("setFrameRate", float.class, int.class, int.class);
            m.invoke(surface, rate, compat, strategy);
        } catch (Throwable ignored) {
            try {
                Method m = Surface.class.getMethod("setFrameRate", float.class, int.class);
                m.invoke(surface, rate, compat);
            } catch (Throwable ignored2) {
                // Best-effort refresh-rate vote on API 30+.
            }
        }
    }

    private static void stopGpuKeepAlive(State state) {
        state.gpuSurfaceReady = false;
        state.gpuIdlePaused = false;
        state.pinnedSurface = null;
        state.pinnedSurfaceFps = -1;
        Runnable pending = state.gpuKeepAliveTick;
        View host = state.gpuKeepAliveHost;
        state.gpuKeepAliveTick = null;
        state.gpuKeepAliveHost = null;
        if (pending != null && host != null) {
            cleanupStep(() -> host.removeCallbacks(pending));
        }
        View node = state.gpuKeepAliveView;
        state.gpuKeepAliveView = null;
        if (node != null && node.getParent() instanceof ViewGroup parent) {
            cleanupStep(() -> parent.removeView(node));
        }
    }

    private static void fixDarkCandidateTextColor(
            android.widget.TextView tv, int lightFallback, State state) {
        if (hasOpaqueLightBackground(tv)) return;
        int cur = tv.getCurrentTextColor();
        if (Color.alpha(cur) != 0 && colorLuminance(cur) < 115f) {
            if (!state.originalCandidateTextColors.containsKey(tv)) {
                state.originalCandidateTextColors.put(tv, tv.getTextColors());
            }
            tv.setTextColor(lightFallback);
        }
        CharSequence text = tv.getText();
        if (text instanceof Spanned spanned && spanned.length() > 0) {
            ForegroundColorSpan[] spans = spanned.getSpans(0, spanned.length(), ForegroundColorSpan.class);
            if (spans != null && spans.length > 0) {
                boolean hasDarkSpan = false;
                for (ForegroundColorSpan span : spans) {
                    int c = span.getForegroundColor();
                    if (Color.alpha(c) != 0 && colorLuminance(c) < 115f) {
                        hasDarkSpan = true;
                        break;
                    }
                }
                if (hasDarkSpan) {
                    if (!state.originalCandidateTexts.containsKey(tv)) {
                        state.originalCandidateTexts.put(tv, text);
                    }
                    SpannableStringBuilder ssb = new SpannableStringBuilder(spanned);
                    for (ForegroundColorSpan span : ssb.getSpans(0, ssb.length(), ForegroundColorSpan.class)) {
                        int c = span.getForegroundColor();
                        if (Color.alpha(c) != 0 && colorLuminance(c) < 115f) {
                            int start = ssb.getSpanStart(span);
                            int end = ssb.getSpanEnd(span);
                            int flags = ssb.getSpanFlags(span);
                            ssb.removeSpan(span);
                            if (start >= 0 && end >= start) {
                                ssb.setSpan(new ForegroundColorSpan(lightFallback), start, end, flags);
                            }
                        }
                    }
                    tv.setText(ssb);
                }
            }
        }
    }

    private static void pruneCandidateTextColors(State state) {
        if (state.originalCandidateTextColors.isEmpty() && state.originalCandidateTexts.isEmpty()) return;
        Map<android.widget.TextView, Boolean> live = new IdentityHashMap<>();
        for (Target target : state.targets) {
            if ((target.kinds & TARGET_CANDIDATES_TEXT) == 0) continue;
            if (target.view.get() instanceof android.widget.TextView tv) {
                live.put(tv, Boolean.TRUE);
            }
        }
        var it = state.originalCandidateTextColors.entrySet().iterator();
        while (it.hasNext()) {
            var entry = it.next();
            if (live.containsKey(entry.getKey())) continue;
            cleanupStep(() -> entry.getKey().setTextColor(entry.getValue()));
            it.remove();
        }
        var textIt = state.originalCandidateTexts.entrySet().iterator();
        while (textIt.hasNext()) {
            var entry = textIt.next();
            if (live.containsKey(entry.getKey())) continue;
            cleanupStep(() -> entry.getKey().setText(entry.getValue()));
            textIt.remove();
        }
    }

    private static void restoreCandidateTextColors(State state) {
        if (!state.originalCandidateTextColors.isEmpty()) {
            for (var entry : state.originalCandidateTextColors.entrySet()) {
                cleanupStep(() -> entry.getKey().setTextColor(entry.getValue()));
            }
            state.originalCandidateTextColors.clear();
        }
        if (!state.originalCandidateTexts.isEmpty()) {
            for (var entry : state.originalCandidateTexts.entrySet()) {
                cleanupStep(() -> entry.getKey().setText(entry.getValue()));
            }
            state.originalCandidateTexts.clear();
        }
    }

    private static boolean hasOpaqueLightBackground(View view) {
        View cur = view;
        for (int hop = 0; hop < 2 && cur != null; hop++) {
            Drawable bg = opacityTarget(cur.getBackground());
            if (bg instanceof android.graphics.drawable.DrawableContainer dc) {
                bg = opacityTarget(dc.getCurrent());
            }
            Integer fill = extractFillColor(bg);
            if (fill != null && Color.alpha(fill) >= 160 && colorLuminance(fill) >= 150f) {
                return true;
            }
            cur = cur.getParent() instanceof View parent ? parent : null;
        }
        return false;
    }

    private static Integer extractFillColor(Drawable bg) {
        if (bg == null) return null;
        if (bg instanceof ColorDrawable c) {
            int col = c.getColor();
            int a = Math.round(Color.alpha(col) * (bg.getAlpha() / 255f));
            return (col & 0x00ffffff) | (a << 24);
        }
        if (bg instanceof GradientDrawable g && g.getColor() != null) {
            int col = g.getColor().getColorForState(g.getState(), g.getColor().getDefaultColor());
            int a = Math.round(Color.alpha(col) * (g.getAlpha() / 255f));
            return (col & 0x00ffffff) | (a << 24);
        }
        return null;
    }

    private static boolean isNightMode(Context context) {
        if (context == null || context.getResources() == null) return false;
        int uiMode = context.getResources().getConfiguration().uiMode;
        return (uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
    }

    private static float colorLuminance(int color) {
        return 0.299f * Color.red(color) + 0.587f * Color.green(color) + 0.114f * Color.blue(color);
    }

}
