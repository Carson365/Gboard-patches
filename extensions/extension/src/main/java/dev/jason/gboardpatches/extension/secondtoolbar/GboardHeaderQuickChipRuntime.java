package dev.jason.gboardpatches.extension.secondtoolbar;

import android.app.Dialog;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.PorterDuff;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.inputmethodservice.InputMethodService;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.ViewTreeObserver;
import android.view.Window;
import android.view.animation.DecelerateInterpolator;
import android.view.inputmethod.EditorInfo;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toast;

import java.lang.ref.WeakReference;
import java.util.WeakHashMap;

import dev.jason.gboardpatches.extension.secondtoolbar.GboardSecondToolbarRuntime.HeaderMetrics;
import dev.jason.gboardpatches.extension.secondtoolbar.GboardSecondToolbarRuntime.HeaderMountTarget;
import dev.jason.gboardpatches.extension.secondtoolbar.GboardSecondToolbarRuntime.ToolbarButton;

/**
 * Renders and positions an optional Quick Chip button directly beside Gboard's left
 * 'Tools' ({@code .entry}) button inside the IME window overlay while reserving
 * non-overlapping horizontal space on the adjacent toolbar/candidates container.
 */
public final class GboardHeaderQuickChipRuntime {
    static final String QUICK_CHIP_TAG = "gboard-header-quick-chip";

    private static final int DEFAULT_LIGHT_ICON_TINT = 0xFFE3E3E3;
    private static final int DEFAULT_DARK_ICON_TINT = 0xFF1F1F1F;
    private static final long[] RETRY_DELAYS_MS = new long[] {0L, 40L, 120L, 280L};

    private static final Object LOCK = new Object();
    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());
    private static final WeakHashMap<View, PaddingReservation> HEADER_RESERVATIONS =
            new WeakHashMap<>();

    private static volatile QuickChipHost quickChipHost;
    private static long sessionGeneration = 0L;
    private static WeakReference<InputMethodService> activeService = new WeakReference<>(null);
    private static WeakReference<EditorInfo> activeEditor = new WeakReference<>(null);
    private static WeakReference<View> activeChip = new WeakReference<>(null);
    private static WeakReference<View> observedAnchorRoot = new WeakReference<>(null);
    private static WeakReference<View> activeReservedContainer = new WeakReference<>(null);
    private static ViewTreeObserver.OnPreDrawListener activePreDrawListener;
    private static View.OnLayoutChangeListener activeLayoutListener;
    private static Runnable pendingAttachRunnable;
    private static String activeTokenSignature = "";
    private static volatile QuickChipState activeState;
    private static volatile WeakReference<View> animatedChipRef = new WeakReference<>(null);
    private static volatile Boolean animatedTargetVisible;

    private static final class PaddingReservation {
        int stockLeft;
        int stockTop;
        int stockRight;
        int stockBottom;
        int lastAppliedLeft;
        int lastAppliedRight;

        PaddingReservation(int left, int top, int right, int bottom) {
            this.stockLeft = left;
            this.stockTop = top;
            this.stockRight = right;
            this.stockBottom = bottom;
            this.lastAppliedLeft = left;
            this.lastAppliedRight = right;
        }
    }

    private GboardHeaderQuickChipRuntime() {
    }

    public interface QuickChipHost {
        QuickChipState loadQuickChipState(Context context);

        boolean triggerButton(InputMethodService service, String token);

        void maybeSyncCatalog(Context context);
    }

    public static final class QuickChipState {
        public final boolean enabled;
        public final boolean showWhileTyping;
        public final ToolbarButton button;
        public final boolean hideWhenPrimaryChipVisible;

        public QuickChipState(boolean enabled, boolean showWhileTyping, ToolbarButton button) {
            this(enabled, showWhileTyping, button, true);
        }

        public QuickChipState(
                boolean enabled,
                boolean showWhileTyping,
                ToolbarButton button,
                boolean hideWhenPrimaryChipVisible) {
            this.enabled = enabled;
            this.showWhileTyping = showWhileTyping;
            this.button = button;
            this.hideWhenPrimaryChipVisible = hideWhenPrimaryChipVisible;
        }
    }

    public static void setQuickChipHost(QuickChipHost host) {
        quickChipHost = host;
    }

    public static void onInputViewStarted(Object receiver) {
        if (!(receiver instanceof InputMethodService service)) {
            return;
        }
        runSafely(() -> {
            EditorInfo editor = service.getCurrentInputEditorInfo();
            long generation;
            synchronized (LOCK) {
                sessionGeneration++;
                generation = sessionGeneration;
                activeService = new WeakReference<>(service);
                activeEditor = new WeakReference<>(editor);
                activeTokenSignature = "";
            }
            cancelPendingCallbacks();
            if (Looper.myLooper() == Looper.getMainLooper()) {
                attachIfReady(service, editor, generation, 0);
            } else {
                postToMain(() -> attachIfReady(service, editor, generation, 0), 0L);
            }
        });
    }

    public static void onSessionEnded() {
        runSafely(() -> {
            long generation;
            synchronized (LOCK) {
                sessionGeneration++;
                generation = sessionGeneration;
                activeService.clear();
                activeEditor.clear();
                activeTokenSignature = "";
            }
            cancelPendingCallbacks();
            detach(generation);
        });
    }

    static void refreshNowForTest() {
        InputMethodService service;
        EditorInfo editor;
        long generation;
        synchronized (LOCK) {
            service = activeService.get();
            editor = activeEditor.get();
            generation = sessionGeneration;
        }
        if (service != null) {
            attachIfReady(service, editor, generation, 0);
        }
    }

    private static void attachIfReady(
            InputMethodService service,
            EditorInfo editor,
            long expectedGeneration,
            int attempt) {
        try {
            if (!isSessionStillValid(service, editor, expectedGeneration)) {
                return;
            }
            QuickChipHost host = quickChipHost;
            if (host == null) {
                detachNow();
                return;
            }
            QuickChipState state = host.loadQuickChipState(service);
            if (state == null || !state.enabled) {
                detachNow();
                return;
            }
            ViewGroup overlayHost = resolveOverlayHost(service);
            HeaderMountTarget mountTarget = GboardSecondToolbarRuntime.resolveHeaderMountTarget(service);
            if (overlayHost == null || mountTarget == null || mountTarget.headerHolder == null) {
                if (attempt + 1 < RETRY_DELAYS_MS.length) {
                    scheduleRetry(service, editor, expectedGeneration, attempt + 1);
                }
                return;
            }
            host.maybeSyncCatalog(service);
            if (state.button == null) {
                detachNow();
                if (attempt + 1 < RETRY_DELAYS_MS.length) {
                    scheduleRetry(service, editor, expectedGeneration, attempt + 1);
                }
                return;
            }

            activeState = state;
            View chipView = ensureChipMounted(
                    overlayHost,
                    service,
                    editor,
                    expectedGeneration,
                    state,
                    mountTarget.headerHolder,
                    host);
            updatePositionAndVisibility(
                    overlayHost, mountTarget.headerHolder, chipView, state);
            installLayoutObservers(
                    overlayHost,
                    mountTarget.headerHolder,
                    service,
                    editor,
                    expectedGeneration,
                    state,
                    host);
        } catch (Throwable ignored) {
        }
    }

    private static ViewGroup resolveOverlayHost(InputMethodService service) {
        if (service == null) {
            return null;
        }
        Dialog dialog = service.getWindow();
        if (dialog == null) {
            return null;
        }
        Window window = dialog.getWindow();
        if (window == null) {
            return null;
        }
        View decorView = window.getDecorView();
        if (decorView == null) {
            return null;
        }
        View inputArea = decorView.findViewById(android.R.id.inputArea);
        if (inputArea instanceof ViewGroup group) {
            return group;
        }
        return decorView instanceof ViewGroup group ? group : null;
    }

    private static View ensureChipMounted(
            ViewGroup overlayHost,
            InputMethodService service,
            EditorInfo editor,
            long expectedGeneration,
            QuickChipState state,
            View headerHolder,
            QuickChipHost host) {
        String signature = state.button.token + ":" + state.button.label + ":" + state.button.disabled;
        View existing = activeChip.get();
        if (existing != null
                && existing.getParent() == overlayHost
                && QUICK_CHIP_TAG.equals(existing.getTag())
                && signature.equals(activeTokenSignature)) {
            styleChipView(existing, service, headerHolder, state.button);
            return existing;
        }

        removeTaggedChips(overlayHost);
        detachNow();

        Context context = service;
        HeaderMetrics metrics = GboardSecondToolbarRuntime.measureHeaderMetrics(context, headerHolder);
        int chipSizePx = computeChipSizePx(context, metrics);

        FrameLayout chip = new FrameLayout(context);
        chip.setTag(QUICK_CHIP_TAG);
        chip.setContentDescription(state.button.label);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            chip.setTooltipText(state.button.label);
        }
        chip.setClickable(!state.button.disabled);
        chip.setEnabled(!state.button.disabled);
        chip.setFocusable(false);
        chip.setAlpha(state.button.disabled ? 0.38f : 1f);
        chip.setElevation(dpToPx(context, 2));

        int iconSizePx = Math.max(dpToPx(context, 16), Math.min(metrics.iconSizePx, chipSizePx - dpToPx(context, 10)));
        if (state.button.icon != null) {
            ImageView iconView = new ImageView(context);
            iconView.setTag("gboard-header-quick-chip-icon");
            iconView.setScaleType(ImageView.ScaleType.FIT_CENTER);
            Drawable iconDrawable = state.button.icon.getConstantState() != null
                    ? state.button.icon.getConstantState().newDrawable(context.getResources()).mutate()
                    : state.button.icon.mutate();
            iconView.setImageDrawable(iconDrawable);
            chip.addView(iconView, new FrameLayout.LayoutParams(
                    iconSizePx, iconSizePx, Gravity.CENTER));
        } else {
            TextView labelView = new TextView(context);
            labelView.setTag("gboard-header-quick-chip-label");
            labelView.setText(shortFallbackLabel(state.button.label));
            labelView.setSingleLine(true);
            labelView.setEllipsize(TextUtils.TruncateAt.END);
            labelView.setGravity(Gravity.CENTER);
            labelView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
            chip.addView(labelView, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.CENTER));
        }

        styleChipView(chip, context, headerHolder, state.button);

        chip.setOnClickListener(view -> {
            try {
                if (state.button.disabled) {
                    return;
                }
                if (!isSessionStillValid(service, editor, expectedGeneration)) {
                    removeFromParent(view);
                    return;
                }
                view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                host.triggerButton(service, state.button.token);
            } catch (Throwable ignored) {
            }
        });
        chip.setOnLongClickListener(view -> {
            try {
                Toast.makeText(context, state.button.label, Toast.LENGTH_SHORT).show();
            } catch (Throwable ignored) {
            }
            return true;
        });

        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                chipSizePx, chipSizePx, Gravity.TOP | Gravity.LEFT);
        overlayHost.addView(chip, lp);
        synchronized (LOCK) {
            activeChip = new WeakReference<>(chip);
            activeTokenSignature = signature;
        }
        return chip;
    }

    private static void styleChipView(
            View chip,
            Context context,
            View headerHolder,
            ToolbarButton button) {
        int iconTint = resolveHeaderIconTint(headerHolder);
        boolean darkSurface = isLightForeground(iconTint);
        int rippleColor = darkSurface ? 0x33FFFFFF : 0x24000000;

        // Match Gboard's native access point chip: transparent idle surface with borderless oval ripple.
        GradientDrawable rippleMask = new GradientDrawable();
        rippleMask.setShape(GradientDrawable.OVAL);
        rippleMask.setColor(Color.WHITE);
        chip.setBackground(new RippleDrawable(ColorStateList.valueOf(rippleColor), null, rippleMask));

        if (chip instanceof ViewGroup group && group.getChildCount() > 0) {
            View child = group.getChildAt(0);
            if (child instanceof ImageView imageView && imageView.getDrawable() != null) {
                Drawable d = imageView.getDrawable().mutate();
                d.setColorFilter(iconTint, PorterDuff.Mode.SRC_IN);
                imageView.setImageDrawable(d);
                ImageView nativeIcon = findReferenceChipImageView(headerHolder);
                if (nativeIcon != null && nativeIcon.getWidth() > 0 && nativeIcon.getHeight() > 0) {
                    int maxIcon = dpToPx(context, 26);
                    int minIcon = dpToPx(context, 18);
                    int targetIconSize = Math.max(
                            minIcon, Math.min(maxIcon, Math.min(nativeIcon.getWidth(), nativeIcon.getHeight())));
                    ViewGroup.LayoutParams lp = imageView.getLayoutParams();
                    if (lp != null && (lp.width != targetIconSize || lp.height != targetIconSize)) {
                        lp.width = targetIconSize;
                        lp.height = targetIconSize;
                        imageView.setLayoutParams(lp);
                    }
                }
            } else if (child instanceof TextView textView) {
                textView.setTextColor(iconTint);
            }
        }
        if (chip.getVisibility() == View.VISIBLE && !Boolean.FALSE.equals(animatedTargetVisible)) {
            chip.setAlpha(button.disabled ? 0.38f : 1f);
        }
    }

    private static void updatePositionAndVisibility(
            ViewGroup overlayHost,
            View headerHolder,
            View chip,
            QuickChipState state) {
        if (chip == null || headerHolder == null || overlayHost == null) {
            restoreHeaderSpaceReservation();
            return;
        }
        if (state == null || !state.enabled || state.button == null) {
            setChipVisibleAnimated(overlayHost, chip, false, 1f, false);
            restoreHeaderSpaceReservation();
            return;
        }
        View entryAnchor = findVisibleToolsEntryAnchor(headerHolder);
        if (entryAnchor == null
                || !isEffectivelyVisibleWithin(entryAnchor, overlayHost)
                || (overlayHost.isAttachedToWindow() && !entryAnchor.isShown())) {
            setChipVisibleAnimated(overlayHost, chip, false, 1f, true);
            restoreHeaderSpaceReservation();
            return;
        }
        boolean copiedPrimaryVisible = isCopiedPrimaryChipVisible(headerHolder, state);
        if (copiedPrimaryVisible
                || (!state.showWhileTyping && isTypingSuggestionsActive(headerHolder))) {
            setChipVisibleAnimated(overlayHost, chip, false, 1f, copiedPrimaryVisible);
            restoreHeaderSpaceReservation();
            return;
        }

        if ((overlayHost.isAttachedToWindow() || headerHolder.isAttachedToWindow())
                && (!headerHolder.isLaidOut() || !entryAnchor.isLaidOut())) {
            setChipVisibleAnimated(overlayHost, chip, false, 1f, true);
            restoreHeaderSpaceReservation();
            return;
        }

        int chipSize = chip.getLayoutParams() != null && chip.getLayoutParams().width > 0
                ? chip.getLayoutParams().width
                : chip.getWidth();
        if (chipSize <= 0) {
            chipSize = dpToPx(chip.getContext(), 36);
        }

        int anchorWidth = entryAnchor.getWidth();
        int anchorHeight = entryAnchor.getHeight();
        if (anchorWidth <= 0 || anchorHeight <= 0) {
            setChipVisibleAnimated(overlayHost, chip, false, 1f, true);
            restoreHeaderSpaceReservation();
            return;
        }

        float[] headerOrigin = computeRelativeOrigin(overlayHost, headerHolder);
        float[] rel = computeRelativeOrigin(overlayHost, entryAnchor);
        float relX = rel[0];
        float relY = rel[1];
        int headerWidth = headerHolder.getWidth();
        int headerHeight = headerHolder.getHeight();
        if (headerWidth > 0 && headerHeight > 0) {
            boolean outsideHeaderY = (relY + anchorHeight) <= headerOrigin[1]
                    || relY >= (headerOrigin[1] + headerHeight);
            boolean outsideHeaderX = (relX + anchorWidth) <= headerOrigin[0]
                    || relX >= (headerOrigin[0] + headerWidth);
            if (outsideHeaderY || outsideHeaderX) {
                setChipVisibleAnimated(overlayHost, chip, false, 1f, true);
                restoreHeaderSpaceReservation();
                return;
            }
        }

        boolean isRtl = headerHolder.getLayoutDirection() == View.LAYOUT_DIRECTION_RTL;
        int gapPx = dpToPx(chip.getContext(), 4);

        float targetX = isRtl
                ? (relX - chipSize - gapPx)
                : (relX + anchorWidth + gapPx);
        float targetY = relY + (anchorHeight - chipSize) * 0.5f;

        int hostWidth = overlayHost.getWidth();
        if (hostWidth > chipSize) {
            targetX = Math.max(0f, Math.min(targetX, hostWidth - chipSize));
        }
        int hostHeight = overlayHost.getHeight();
        if (headerHeight > chipSize) {
            float minY = Math.max(0f, headerOrigin[1]);
            float maxY = hostHeight > chipSize
                    ? Math.min(headerOrigin[1] + headerHeight - chipSize, hostHeight - chipSize)
                    : (headerOrigin[1] + headerHeight - chipSize);
            if (maxY >= minY) {
                targetY = Math.max(minY, Math.min(targetY, maxY));
            }
        } else if (hostHeight > chipSize) {
            targetY = Math.max(0f, Math.min(targetY, hostHeight - chipSize));
        }

        applyHeaderSpaceReservation(
                overlayHost, headerHolder, entryAnchor, targetX, chipSize, gapPx, isRtl);

        chip.setTranslationX(targetX);
        chip.setTranslationY(targetY);
        setChipVisibleAnimated(
                overlayHost, chip, true, state.button.disabled ? 0.38f : 1f, false);
    }

    private static void setChipVisibleAnimated(
            ViewGroup overlayHost,
            View chip,
            boolean visible,
            float targetAlpha,
            boolean immediate) {
        View prevChip = animatedChipRef.get();
        Boolean prevVisible = animatedTargetVisible;
        if (prevChip == chip && prevVisible != null && prevVisible.booleanValue() == visible) {
            if (visible && chip.getVisibility() == View.VISIBLE && !chip.hasTransientState()) {
                chip.setAlpha(targetAlpha);
            } else if (!visible && immediate && chip.getVisibility() != View.GONE) {
                chip.animate().cancel();
                chip.setAlpha(0f);
                chip.setScaleX(1f);
                chip.setScaleY(1f);
                chip.setVisibility(View.GONE);
            }
            return;
        }
        animatedChipRef = new WeakReference<>(chip);
        animatedTargetVisible = visible;
        chip.animate().cancel();
        if (!overlayHost.isAttachedToWindow() || (!visible && immediate)) {
            chip.setAlpha(visible ? targetAlpha : 0f);
            chip.setScaleX(1f);
            chip.setScaleY(1f);
            chip.setVisibility(visible ? View.VISIBLE : View.GONE);
            return;
        }
        if (visible) {
            if (chip.getVisibility() != View.VISIBLE) {
                chip.setAlpha(0f);
                chip.setScaleX(0.82f);
                chip.setScaleY(0.82f);
                chip.setVisibility(View.VISIBLE);
            }
            chip.animate()
                    .alpha(targetAlpha)
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(150L)
                    .setInterpolator(new DecelerateInterpolator())
                    .withEndAction(null)
                    .start();
        } else {
            if (chip.getVisibility() != View.VISIBLE) {
                chip.setVisibility(View.GONE);
                chip.setAlpha(0f);
                chip.setScaleX(1f);
                chip.setScaleY(1f);
                return;
            }
            chip.animate()
                    .alpha(0f)
                    .scaleX(0.82f)
                    .scaleY(0.82f)
                    .setDuration(110L)
                    .setInterpolator(new DecelerateInterpolator())
                    .withEndAction(() -> {
                        if (animatedChipRef.get() == chip && Boolean.FALSE.equals(animatedTargetVisible)) {
                            chip.setVisibility(View.GONE);
                            chip.setScaleX(1f);
                            chip.setScaleY(1f);
                        }
                    })
                    .start();
        }
    }

    private static void applyHeaderSpaceReservation(
            ViewGroup overlayHost,
            View headerHolder,
            View entryAnchor,
            float chipX,
            int chipSize,
            int gapPx,
            boolean isRtl) {
        View container = resolveHeaderContentContainer(headerHolder, entryAnchor);
        View prevContainer = activeReservedContainer.get();
        if (prevContainer != null && prevContainer != container) {
            restoreReservationForView(prevContainer);
        }
        if (container == null) {
            activeReservedContainer.clear();
            return;
        }
        activeReservedContainer = new WeakReference<>(container);

        PaddingReservation reservation = HEADER_RESERVATIONS.get(container);
        int curLeft = container.getPaddingLeft();
        int curTop = container.getPaddingTop();
        int curRight = container.getPaddingRight();
        int curBottom = container.getPaddingBottom();
        if (reservation == null) {
            reservation = new PaddingReservation(curLeft, curTop, curRight, curBottom);
            HEADER_RESERVATIONS.put(container, reservation);
        } else {
            if (curLeft != reservation.lastAppliedLeft) {
                reservation.stockLeft = curLeft;
            }
            if (curRight != reservation.lastAppliedRight) {
                reservation.stockRight = curRight;
            }
            reservation.stockTop = curTop;
            reservation.stockBottom = curBottom;
        }

        int extraLeft = 0;
        int extraRight = 0;
        float[] containerOrigin = computeRelativeOrigin(overlayHost, container);
        int containerWidth = container.getWidth() > 0
                ? container.getWidth()
                : (container.getLayoutParams() != null ? container.getLayoutParams().width : 0);
        if (containerWidth > 0) {
            if (isRtl) {
                float requiredRight = chipX - gapPx;
                float stockContentRight = containerOrigin[0] + containerWidth - reservation.stockRight;
                extraRight = Math.max(0, Math.round(stockContentRight - requiredRight));
            } else {
                float requiredLeft = chipX + chipSize + gapPx;
                float stockContentLeft = containerOrigin[0] + reservation.stockLeft;
                extraLeft = Math.max(0, Math.round(requiredLeft - stockContentLeft));
            }
        } else {
            int fallbackReserve = chipSize + gapPx * 2;
            if (isRtl) {
                extraRight = Math.max(0, fallbackReserve - reservation.stockRight);
            } else {
                extraLeft = Math.max(0, fallbackReserve - reservation.stockLeft);
            }
        }

        int targetLeft = reservation.stockLeft + extraLeft;
        int targetRight = reservation.stockRight + extraRight;
        if (curLeft != targetLeft || curRight != targetRight) {
            reservation.lastAppliedLeft = targetLeft;
            reservation.lastAppliedRight = targetRight;
            container.setPadding(
                    targetLeft,
                    reservation.stockTop,
                    targetRight,
                    reservation.stockBottom);
        }
    }

    private static void restoreHeaderSpaceReservation() {
        View container = activeReservedContainer.get();
        activeReservedContainer.clear();
        if (container != null) {
            restoreReservationForView(container);
        }
    }

    private static void restoreReservationForView(View container) {
        PaddingReservation reservation = HEADER_RESERVATIONS.remove(container);
        if (reservation == null) {
            return;
        }
        int curLeft = container.getPaddingLeft();
        int curRight = container.getPaddingRight();
        if (curLeft == reservation.lastAppliedLeft || curRight == reservation.lastAppliedRight) {
            container.setPadding(
                    reservation.stockLeft,
                    reservation.stockTop,
                    reservation.stockRight,
                    reservation.stockBottom);
        }
    }

    static View resolveHeaderContentContainer(View headerHolder, View entryAnchor) {
        if (headerHolder == null || entryAnchor == null) {
            return null;
        }
        ViewParent parent = entryAnchor.getParent();
        View entryBranch = entryAnchor;
        while (parent instanceof ViewGroup parentView && parentView != headerHolder) {
            if (parentView.getChildCount() > 1 && containsHeaderContent(parentView, entryAnchor)) {
                break;
            }
            entryBranch = parentView;
            parent = parentView.getParent();
        }
        if (!(entryBranch.getParent() instanceof ViewGroup siblingHost)) {
            return null;
        }
        View fallbackGroup = null;
        View fallbackLeaf = null;
        for (int i = 0; i < siblingHost.getChildCount(); i++) {
            View child = siblingHost.getChildAt(i);
            if (child == entryBranch || child == entryAnchor
                    || QUICK_CHIP_TAG.equals(child.getTag())) {
                continue;
            }
            if (child instanceof ViewGroup) {
                if (containsHeaderContent(child, entryAnchor)) {
                    return child;
                }
                if (fallbackGroup == null && child.getVisibility() != View.GONE) {
                    fallbackGroup = child;
                }
            } else if (fallbackLeaf == null
                    && child.getVisibility() != View.GONE
                    && child instanceof TextView) {
                fallbackLeaf = child;
            }
        }
        return fallbackGroup != null ? fallbackGroup : fallbackLeaf;
    }

    private static boolean containsHeaderContent(View root, View entryAnchor) {
        return containsHeaderContentRecursive(root, entryAnchor, 0);
    }

    private static boolean containsHeaderContentRecursive(
            View current, View entryAnchor, int depth) {
        if (current == null || current == entryAnchor || depth > 10) {
            return false;
        }
        String className = current.getClass().getName();
        if (className.contains("AccessPointsBar")
                || className.contains("CandidatesHolderView")) {
            return true;
        }
        Object tag = current.getTag();
        String tagStr = tag instanceof String s ? s : "";
        if (tagStr.contains(".for-access-point") && !tagStr.contains(".entry")) {
            return true;
        }
        if (current instanceof TextView) {
            return true;
        }
        if (current instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                if (containsHeaderContentRecursive(group.getChildAt(i), entryAnchor, depth + 1)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static float[] computeRelativeOrigin(ViewGroup overlayHost, View target) {
        int[] hostLoc = new int[2];
        int[] targetLoc = new int[2];
        overlayHost.getLocationInWindow(hostLoc);
        target.getLocationInWindow(targetLoc);
        int dx = targetLoc[0] - hostLoc[0];
        int dy = targetLoc[1] - hostLoc[1];
        if (dx == 0 && dy == 0 && target != overlayHost) {
            // Robolectric views before real window attach often report (0,0) in getLocationInWindow;
            // fall back to offset accumulation within the shared parent tree.
            float accX = 0f;
            float accY = 0f;
            View current = target;
            while (current != null && current != overlayHost) {
                accX += current.getLeft() + current.getTranslationX();
                accY += current.getTop() + current.getTranslationY();
                ViewParent parent = current.getParent();
                current = parent instanceof View v ? v : null;
            }
            if (current == overlayHost) {
                return new float[] {accX, accY};
            }
        }
        return new float[] {dx, dy};
    }

    private static boolean isEffectivelyVisibleWithin(View view, View root) {
        View current = view;
        while (current != null) {
            if (current.getVisibility() != View.VISIBLE) {
                return false;
            }
            if (current == root) {
                return true;
            }
            ViewParent parent = current.getParent();
            current = parent instanceof View v ? v : null;
        }
        return false;
    }

    static View findVisibleToolsEntryAnchor(View root) {
        View entryIconOrView = findEntryTaggedViewRecursive(root, 0);
        if (entryIconOrView == null) {
            return null;
        }
        View current = entryIconOrView;
        View bestClickable = entryIconOrView;
        while (current != null && current != root) {
            if (current.isClickable()) {
                bestClickable = current;
            }
            ViewParent parent = current.getParent();
            current = parent instanceof View v ? v : null;
        }
        return bestClickable;
    }

    private static View findEntryTaggedViewRecursive(View current, int depth) {
        if (current == null || depth > 14 || current.getVisibility() != View.VISIBLE) {
            return null;
        }
        Object tag = current.getTag();
        String tagStr = tag instanceof String s ? s : "";
        if (!QUICK_CHIP_TAG.equals(tagStr) && tagStr.contains(".entry")) {
            return current;
        }
        if (current instanceof ViewGroup group) {
            for (int index = 0; index < group.getChildCount(); index++) {
                View found = findEntryTaggedViewRecursive(group.getChildAt(index), depth + 1);
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    static boolean isTypingSuggestionsActive(View headerHolder) {
        int[] counts = new int[2]; // [0] = nonEntryAccessPointCount, [1] = visibleTextCount
        collectHeaderContentCounts(headerHolder, counts, 0);
        return counts[1] > 0 && counts[0] < 2;
    }

    static boolean isCopiedPrimaryChipVisible(View headerHolder, QuickChipState state) {
        if (headerHolder == null || state == null || !state.enabled || state.button == null) {
            return false;
        }
        int[] result = new int[2]; // [0] = visiblePrimaryChips, [1] = exactMatchFound
        collectVisiblePrimaryChips(headerHolder, headerHolder, state.button, result, 0);
        if (result[1] > 0) {
            return true;
        }
        return state.hideWhenPrimaryChipVisible && result[0] > 0;
    }

    private static void collectVisiblePrimaryChips(
            View current,
            View headerHolder,
            ToolbarButton button,
            int[] result,
            int depth) {
        if (current == null || depth > 14 || current.getVisibility() != View.VISIBLE) {
            return;
        }
        Object tag = current.getTag();
        String tagStr = tag instanceof String s ? s : "";
        if (QUICK_CHIP_TAG.equals(tagStr)) {
            return;
        }
        if (tagStr.contains(".for-access-point") && !tagStr.contains(".entry")) {
            boolean hasWidth = !headerHolder.isLaidOut() || current.getWidth() > 0;
            if (hasWidth) {
                result[0]++;
                if (matchesButtonIdentity(current, tagStr, button)) {
                    result[1] = 1;
                }
            }
            return;
        }
        if (current instanceof ViewGroup group) {
            for (int index = 0; index < group.getChildCount(); index++) {
                collectVisiblePrimaryChips(
                        group.getChildAt(index), headerHolder, button, result, depth + 1);
            }
        }
    }

    private static boolean matchesButtonIdentity(View chip, String tagStr, ToolbarButton button) {
        if (button == null) {
            return false;
        }
        if (button.token != null && !button.token.isEmpty()) {
            String lowerTag = tagStr.toLowerCase(java.util.Locale.ROOT);
            String lowerToken = button.token.toLowerCase(java.util.Locale.ROOT);
            if (lowerTag.contains(lowerToken)) {
                return true;
            }
        }
        String label = button.label == null ? "" : button.label.trim();
        if (label.isEmpty()) {
            return false;
        }
        return hasMatchingContentDescription(chip, label, 0);
    }

    private static boolean hasMatchingContentDescription(View view, String label, int depth) {
        if (view == null || depth > 4 || view.getVisibility() != View.VISIBLE) {
            return false;
        }
        CharSequence cd = view.getContentDescription();
        if (cd != null && label.equalsIgnoreCase(cd.toString().trim())) {
            return true;
        }
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                if (hasMatchingContentDescription(group.getChildAt(i), label, depth + 1)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static ImageView findReferenceChipImageView(View headerHolder) {
        View primaryChip = findFirstVisiblePrimaryChip(headerHolder, 0);
        ImageView chipImage = findFirstImageView(primaryChip);
        if (chipImage != null) {
            return chipImage;
        }
        return findFirstImageView(findEntryTaggedViewRecursive(headerHolder, 0));
    }

    private static View findFirstVisiblePrimaryChip(View current, int depth) {
        if (current == null || depth > 14 || current.getVisibility() != View.VISIBLE) {
            return null;
        }
        Object tag = current.getTag();
        String tagStr = tag instanceof String s ? s : "";
        if (QUICK_CHIP_TAG.equals(tagStr)) {
            return null;
        }
        if (tagStr.contains(".for-access-point") && !tagStr.contains(".entry")) {
            return current;
        }
        if (current instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                View found = findFirstVisiblePrimaryChip(group.getChildAt(i), depth + 1);
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    private static void collectHeaderContentCounts(View current, int[] counts, int depth) {
        if (current == null || depth > 14 || current.getVisibility() != View.VISIBLE) {
            return;
        }
        Object tag = current.getTag();
        String tagStr = tag instanceof String s ? s : "";
        if (QUICK_CHIP_TAG.equals(tagStr)) {
            return;
        }
        if (tagStr.contains(".for-access-point") && !tagStr.contains(".entry")) {
            counts[0]++;
        }
        if (current instanceof TextView tv && !TextUtils.isEmpty(tv.getText())) {
            counts[1]++;
        }
        if (current instanceof ViewGroup group) {
            for (int index = 0; index < group.getChildCount(); index++) {
                collectHeaderContentCounts(group.getChildAt(index), counts, depth + 1);
            }
        }
    }

    private static void installLayoutObservers(
            ViewGroup overlayHost,
            View headerHolder,
            InputMethodService service,
            EditorInfo editor,
            long expectedGeneration,
            QuickChipState state,
            QuickChipHost host) {
        detachLayoutObservers();
        ViewTreeObserver vto = headerHolder.getViewTreeObserver();
        ViewTreeObserver.OnPreDrawListener preDraw = () -> {
            try {
                if (!isSessionStillValid(service, editor, expectedGeneration)) {
                    detachLayoutObservers();
                    return true;
                }
                View chip = activeChip.get();
                QuickChipState latest = host.loadQuickChipState(service);
                if (latest == null || !latest.enabled || latest.button == null) {
                    detachNow();
                    return true;
                }
                activeState = latest;
                if (chip == null || chip.getParent() != overlayHost) {
                    chip = ensureChipMounted(
                            overlayHost,
                            service,
                            editor,
                            expectedGeneration,
                            latest,
                            headerHolder,
                            host);
                } else {
                    styleChipView(chip, service, headerHolder, latest.button);
                }
                updatePositionAndVisibility(
                        overlayHost, headerHolder, chip, latest);
            } catch (Throwable ignored) {
            }
            return true;
        };
        View.OnLayoutChangeListener layoutListener = (v, l, t, r, b, ol, ot, or, ob) -> {
            try {
                if (!isSessionStillValid(service, editor, expectedGeneration)) {
                    detachLayoutObservers();
                    return;
                }
                View chip = activeChip.get();
                if (chip != null) {
                    QuickChipState latest = activeState != null ? activeState : state;
                    updatePositionAndVisibility(
                            overlayHost, headerHolder, chip, latest);
                }
            } catch (Throwable ignored) {
            }
        };
        if (vto != null && vto.isAlive()) {
            vto.addOnPreDrawListener(preDraw);
        }
        headerHolder.addOnLayoutChangeListener(layoutListener);
        synchronized (LOCK) {
            observedAnchorRoot = new WeakReference<>(headerHolder);
            activePreDrawListener = preDraw;
            activeLayoutListener = layoutListener;
        }
    }

    private static void detachLayoutObservers() {
        View target;
        ViewTreeObserver.OnPreDrawListener preDraw;
        View.OnLayoutChangeListener layout;
        synchronized (LOCK) {
            target = observedAnchorRoot.get();
            preDraw = activePreDrawListener;
            layout = activeLayoutListener;
            observedAnchorRoot.clear();
            activePreDrawListener = null;
            activeLayoutListener = null;
        }
        if (target != null) {
            if (layout != null) {
                target.removeOnLayoutChangeListener(layout);
            }
            if (preDraw != null) {
                ViewTreeObserver vto = target.getViewTreeObserver();
                if (vto != null && vto.isAlive()) {
                    vto.removeOnPreDrawListener(preDraw);
                }
            }
        }
    }

    private static int resolveHeaderIconTint(View headerHolder) {
        View entry = findEntryTaggedViewRecursive(headerHolder, 0);
        ImageView entryImage = findFirstImageView(entry);
        if (entryImage != null) {
            ColorStateList tintList = entryImage.getImageTintList();
            if (tintList != null) {
                int tintColor = tintList.getColorForState(
                        entryImage.getDrawableState(), tintList.getDefaultColor());
                if (Color.alpha(tintColor) >= 32) {
                    return tintColor;
                }
            }
            if (entryImage.getColorFilter() != null) {
                Integer filterColor = extractColorFromFilter(entryImage.getColorFilter());
                if (filterColor != null) {
                    return filterColor.intValue();
                }
            }
            Drawable d = entryImage.getDrawable();
            if (d != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP
                    && d.getColorFilter() != null) {
                Integer filterColor = extractColorFromFilter(d.getColorFilter());
                if (filterColor != null) {
                    return filterColor.intValue();
                }
            }
        }
        Drawable headerBg = GboardSecondToolbarRuntime.findHeaderAreaBackground(headerHolder);
        if (headerBg instanceof ColorDrawable cd) {
            return isLightColor(cd.getColor()) ? DEFAULT_DARK_ICON_TINT : DEFAULT_LIGHT_ICON_TINT;
        }
        return DEFAULT_LIGHT_ICON_TINT;
    }

    private static ImageView findFirstImageView(View view) {
        if (view instanceof ImageView iv) {
            return iv;
        }
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                ImageView found = findFirstImageView(group.getChildAt(i));
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    private static Integer extractColorFromFilter(android.graphics.ColorFilter filter) {
        if (filter == null) {
            return null;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                && filter instanceof android.graphics.BlendModeColorFilter bmcf) {
            int color = bmcf.getColor();
            if (Color.alpha(color) >= 32) {
                return Integer.valueOf(color);
            }
        }
        android.graphics.Bitmap probe = null;
        try {
            probe = android.graphics.Bitmap.createBitmap(
                    1, 1, android.graphics.Bitmap.Config.ARGB_8888);
            android.graphics.Canvas canvas = new android.graphics.Canvas(probe);
            android.graphics.Paint paint = new android.graphics.Paint();
            paint.setColor(Color.WHITE);
            paint.setColorFilter(filter);
            canvas.drawRect(0f, 0f, 1f, 1f, paint);
            int pixel = probe.getPixel(0, 0);
            return Color.alpha(pixel) >= 32 ? Integer.valueOf(pixel) : null;
        } catch (Throwable ignored) {
            return null;
        } finally {
            if (probe != null) {
                probe.recycle();
            }
        }
    }

    private static boolean isLightColor(int color) {
        double luminance = (0.299d * Color.red(color)
                + 0.587d * Color.green(color)
                + 0.114d * Color.blue(color)) / 255d;
        return luminance > 0.5d;
    }

    private static boolean isLightForeground(int color) {
        return isLightColor(color);
    }

    private static int computeChipSizePx(Context context, HeaderMetrics metrics) {
        int base = metrics != null && metrics.iconSizePx > 0
                ? metrics.iconSizePx + dpToPx(context, 14)
                : dpToPx(context, 36);
        int barCap = metrics != null && metrics.barHeightPx > 0
                ? Math.max(dpToPx(context, 34), metrics.barHeightPx - dpToPx(context, 6))
                : dpToPx(context, 42);
        return Math.max(dpToPx(context, 32), Math.min(base, barCap));
    }

    private static int dpToPx(Context context, int dp) {
        if (context == null) {
            return dp * 3;
        }
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, dp, context.getResources().getDisplayMetrics()));
    }

    private static String shortFallbackLabel(String label) {
        if (label == null || label.isEmpty()) {
            return "?";
        }
        int end = label.offsetByCodePoints(0, Math.min(2, label.codePointCount(0, label.length())));
        return label.substring(0, end);
    }

    private static boolean isSessionStillValid(
            InputMethodService expectedService,
            EditorInfo expectedEditor,
            long expectedGeneration) {
        synchronized (LOCK) {
            if (sessionGeneration != expectedGeneration
                    || activeService.get() != expectedService
                    || activeEditor.get() != expectedEditor) {
                return false;
            }
        }
        return expectedService != null
                && expectedService.getCurrentInputEditorInfo() == expectedEditor;
    }

    private static void scheduleRetry(
            InputMethodService service,
            EditorInfo editor,
            long expectedGeneration,
            int nextAttempt) {
        long delayMs = RETRY_DELAYS_MS[nextAttempt];
        Runnable task = () -> attachIfReady(service, editor, expectedGeneration, nextAttempt);
        synchronized (LOCK) {
            pendingAttachRunnable = task;
        }
        postToMain(task, delayMs);
    }

    private static void postToMain(Runnable runnable, long delayMs) {
        if (delayMs <= 0L) {
            MAIN_HANDLER.post(runnable);
        } else {
            MAIN_HANDLER.postDelayed(runnable, delayMs);
        }
    }

    private static void cancelPendingCallbacks() {
        Runnable pending;
        synchronized (LOCK) {
            pending = pendingAttachRunnable;
            pendingAttachRunnable = null;
        }
        if (pending != null) {
            MAIN_HANDLER.removeCallbacks(pending);
        }
    }

    private static void detach(long generation) {
        Runnable action = () -> {
            synchronized (LOCK) {
                if (generation != sessionGeneration) {
                    return;
                }
            }
            detachNow();
        };
        if (Looper.myLooper() == Looper.getMainLooper()) {
            action.run();
        } else {
            MAIN_HANDLER.post(action);
        }
    }

    static void detachNow() {
        detachLayoutObservers();
        restoreHeaderSpaceReservation();
        View chip;
        synchronized (LOCK) {
            chip = activeChip.get();
            activeChip.clear();
            activeTokenSignature = "";
            activeState = null;
            animatedChipRef.clear();
            animatedTargetVisible = null;
        }
        if (chip != null) {
            chip.animate().cancel();
        }
        removeFromParent(chip);
    }

    private static void removeTaggedChips(ViewGroup container) {
        if (container == null) {
            return;
        }
        for (int index = container.getChildCount() - 1; index >= 0; index--) {
            if (QUICK_CHIP_TAG.equals(container.getChildAt(index).getTag())) {
                container.removeViewAt(index);
            }
        }
    }

    private static void removeFromParent(View view) {
        if (view != null && view.getParent() instanceof ViewGroup group) {
            group.removeView(view);
        }
    }

    private static void runSafely(Runnable runnable) {
        try {
            runnable.run();
        } catch (Throwable ignored) {
        }
    }

    public static void resetForTests() {
        cancelPendingCallbacks();
        detachNow();
        HEADER_RESERVATIONS.clear();
        synchronized (LOCK) {
            sessionGeneration = 0L;
            activeService.clear();
            activeEditor.clear();
            quickChipHost = null;
            activeTokenSignature = "";
            activeState = null;
            animatedChipRef.clear();
            animatedTargetVisible = null;
        }
    }
}
