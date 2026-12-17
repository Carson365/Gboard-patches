package dev.jason.gboardpatches.extension.frostedglass;

import android.graphics.Insets;
import android.graphics.Rect;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.view.WindowInsets;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.WeakHashMap;

/**
 * Aligns {@code DragConfirmationPopupView} suggestion card and highlight bounds from IME
 * window coordinates into the popup overlay window's own coordinate space.
 *
 * <p>Stock Gboard computes {@code DragConfirmationPopupView.v(candidateView)} via
 * {@code ViewUtil.getViewBounds(candidateView, null, rect)}, which resolves relative to the
 * IME window DecorView rather than the popup overlay window. When the IME window sits at a
 * different screen origin than {@code PopupImeWindowManager} (or is height-locked by Frosted
 * Glass), both the highlight drawable and dragged suggestion card appear shifted unless translated
 * by the screen-origin delta between the candidate view and popup window.
 */
public final class GboardDragPopupAlignmentRuntime {
    private static final WeakHashMap<View, WeakReference<View>> ACTIVE_CANDIDATES =
            new WeakHashMap<>();
    private static final WeakHashMap<View, Boolean> OBSERVED_POPUPS =
            new WeakHashMap<>();
    private static final ThreadLocal<Boolean> ADJUSTING_LAYOUT =
            ThreadLocal.withInitial(() -> Boolean.FALSE);

    private static WeakReference<View> activePopupRef = new WeakReference<>(null);
    private static volatile PopupBindings cachedBindings;

    private GboardDragPopupAlignmentRuntime() {
    }

    public static void beginShow(Object popupObj, View candidateView) {
        if (!(popupObj instanceof View popup) || candidateView == null) {
            return;
        }
        try {
            activePopupRef = new WeakReference<>(popup);
            ACTIVE_CANDIDATES.put(popup, new WeakReference<>(candidateView));
            ensurePopupObservers(popup);
        } catch (Throwable ignored) {
        }
    }

    public static Rect adjustViewRect(View targetView, Rect rect) {
        if (rect == null || targetView == null) {
            return rect;
        }
        try {
            if (!targetView.isAttachedToWindow()) {
                return rect;
            }
            View popup = activePopupRef.get();
            if (popup != null && popup.isAttachedToWindow()) {
                int[] targetScreen = new int[2];
                int[] popupScreen = new int[2];
                targetView.getLocationOnScreen(targetScreen);
                popup.getLocationOnScreen(popupScreen);
                if (hasNonZeroOrigin(targetScreen) || hasNonZeroOrigin(popupScreen)) {
                    rect.offsetTo(
                            targetScreen[0] - popupScreen[0],
                            targetScreen[1] - popupScreen[1]);
                }
                return rect;
            }
            WeakReference<View> trackedRef = popup != null ? ACTIVE_CANDIDATES.get(popup) : null;
            View trackedCandidate = trackedRef != null ? trackedRef.get() : null;
            if (targetView == trackedCandidate) {
                int[] targetScreen = new int[2];
                targetView.getLocationOnScreen(targetScreen);
                if (hasNonZeroOrigin(targetScreen)) {
                    int[] estimatedPopupOrigin = resolveEstimatedPopupOrigin(targetView);
                    rect.offsetTo(
                            targetScreen[0] - estimatedPopupOrigin[0],
                            targetScreen[1] - estimatedPopupOrigin[1]);
                }
            }
        } catch (Throwable ignored) {
        }
        return rect;
    }

    public static void afterPopupLayout(Object popupObj) {
        if (Boolean.TRUE.equals(ADJUSTING_LAYOUT.get())) {
            return;
        }
        if (!(popupObj instanceof ViewGroup popup) || !popup.isAttachedToWindow()) {
            return;
        }
        try {
            WeakReference<View> candidateRef = ACTIVE_CANDIDATES.get(popup);
            View candidate = candidateRef != null ? candidateRef.get() : null;
            if (candidate == null || !candidate.isAttachedToWindow()) {
                return;
            }
            int[] candScreen = new int[2];
            int[] popupScreen = new int[2];
            candidate.getLocationOnScreen(candScreen);
            popup.getLocationOnScreen(popupScreen);
            if (!hasNonZeroOrigin(candScreen) && !hasNonZeroOrigin(popupScreen)) {
                return;
            }
            int desiredLeft = candScreen[0] - popupScreen[0];
            int desiredTop = candScreen[1] - popupScreen[1];

            PopupBindings bindings = bindingsFor(popup.getClass());
            if (bindings == null) {
                return;
            }
            ColorDrawable highlight = bindings.highlightField != null
                    ? (ColorDrawable) bindings.highlightField.get(popup)
                    : null;
            Rect currentHighlight = highlight != null ? highlight.getBounds() : null;
            if (currentHighlight == null
                    || currentHighlight.width() <= 0
                    || currentHighlight.height() <= 0) {
                return;
            }
            View topSpacer = bindings.spacerField != null
                    ? (View) bindings.spacerField.get(popup)
                    : null;
            ViewGroup.LayoutParams spacerLp = topSpacer != null ? topSpacer.getLayoutParams() : null;
            boolean highlightMatches =
                    currentHighlight.left == desiredLeft && currentHighlight.top == desiredTop;
            boolean spacerMatches =
                    spacerLp == null || desiredTop < 0 || spacerLp.height == desiredTop;
            if (highlightMatches && spacerMatches) {
                return;
            }

            Rect updatedSource = new Rect(currentHighlight);
            updatedSource.offsetTo(desiredLeft, desiredTop);
            highlight.setBounds(updatedSource);
            highlight.invalidateSelf();

            if (topSpacer != null && spacerLp != null && spacerLp.height != desiredTop && desiredTop >= 0) {
                spacerLp.height = desiredTop;
                topSpacer.setLayoutParams(spacerLp);
                int width = popup.getWidth();
                int height = popup.getHeight();
                if (width > 0 && height > 0) {
                    ADJUSTING_LAYOUT.set(Boolean.TRUE);
                    try {
                        popup.measure(
                                View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY));
                        popup.layout(
                                popup.getLeft(),
                                popup.getTop(),
                                popup.getRight(),
                                popup.getBottom());
                    } finally {
                        ADJUSTING_LAYOUT.set(Boolean.FALSE);
                    }
                }
            }

            View trashIcon = bindings.trashIconField != null
                    ? (View) bindings.trashIconField.get(popup)
                    : null;
            Object tracker = bindings.trackerField != null
                    ? bindings.trackerField.get(popup)
                    : null;
            Drawable cardDrawable = bindings.cardField != null
                    ? (Drawable) bindings.cardField.get(popup)
                    : null;
            if (tracker != null && cardDrawable != null && trashIcon != null) {
                Rect trashRect = new Rect();
                if (trashIcon.isAttachedToWindow() && trashIcon.getWidth() > 0) {
                    int[] trashScreen = new int[2];
                    trashIcon.getLocationOnScreen(trashScreen);
                    int tLeft = trashScreen[0] - popupScreen[0];
                    int tTop = trashScreen[1] - popupScreen[1];
                    trashRect.set(
                            tLeft,
                            tTop,
                            tLeft + trashIcon.getWidth(),
                            tTop + trashIcon.getHeight());
                } else {
                    trashRect.set(updatedSource);
                }
                float anchorX = bindings.trackerAnchorXField.getFloat(tracker);
                float anchorY = bindings.trackerAnchorYField.getFloat(tracker);
                bindings.trackerPrepareMethod.invoke(
                        tracker, updatedSource, trashRect, anchorX, anchorY);
                Rect cardBounds = (Rect) bindings.trackerBoundsMethod.invoke(tracker);
                if (cardBounds != null) {
                    cardDrawable.setBounds(cardBounds);
                    cardDrawable.invalidateSelf();
                }
            }
            popup.invalidate();
        } catch (Throwable ignored) {
        }
    }

    private static void ensurePopupObservers(View popup) {
        synchronized (OBSERVED_POPUPS) {
            if (Boolean.TRUE.equals(OBSERVED_POPUPS.get(popup))) {
                return;
            }
            OBSERVED_POPUPS.put(popup, Boolean.TRUE);
        }
        popup.addOnLayoutChangeListener((v, left, top, right, bottom, oL, oT, oR, oB) -> {
            if (activePopupRef.get() == v) {
                afterPopupLayout(v);
            }
        });
        ViewTreeObserver.OnPreDrawListener preDrawListener = () -> {
            if (activePopupRef.get() == popup
                    && popup.isAttachedToWindow()
                    && popup.getVisibility() == View.VISIBLE) {
                afterPopupLayout(popup);
            }
            return true;
        };
        attachPreDrawObserver(popup, preDrawListener);
        popup.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override
            public void onViewAttachedToWindow(View v) {
                attachPreDrawObserver(v, preDrawListener);
            }

            @Override
            public void onViewDetachedFromWindow(View v) {
            }
        });
    }

    private static void attachPreDrawObserver(
            View popup,
            ViewTreeObserver.OnPreDrawListener listener) {
        ViewTreeObserver vto = popup.getViewTreeObserver();
        if (vto != null && vto.isAlive()) {
            vto.removeOnPreDrawListener(listener);
            vto.addOnPreDrawListener(listener);
        }
    }

    private static int[] resolveEstimatedPopupOrigin(View candidateView) {
        if (Build.VERSION.SDK_INT >= 30) {
            WindowInsets insets = candidateView.getRootWindowInsets();
            if (insets != null) {
                Insets bars = insets.getInsetsIgnoringVisibility(
                        WindowInsets.Type.statusBars() | WindowInsets.Type.displayCutout());
                return new int[] {Math.max(0, bars.left), Math.max(0, bars.top)};
            }
        }
        return new int[] {0, 0};
    }

    private static boolean hasNonZeroOrigin(int[] loc) {
        return loc[0] != 0 || loc[1] != 0;
    }

    private static PopupBindings bindingsFor(Class<?> popupClass) {
        PopupBindings existing = cachedBindings;
        if (existing != null && existing.ownerClass == popupClass) {
            return existing;
        }
        Field highlightField = null;
        Field spacerField = null;
        Field trashIconField = null;
        Field cardField = null;
        Field trackerField = null;
        Method prepareMethod = null;
        Method boundsMethod = null;
        Field anchorXField = null;
        Field anchorYField = null;

        for (Field field : popupClass.getDeclaredFields()) {
            Class<?> type = field.getType();
            if (type == ColorDrawable.class) {
                highlightField = field;
            } else if (type == View.class) {
                spacerField = field;
            } else if (type == android.widget.ImageView.class) {
                trashIconField = field;
            } else if (Drawable.class.isAssignableFrom(type) && type != ColorDrawable.class) {
                cardField = field;
            } else if (!type.isPrimitive() && !type.getName().startsWith("android.")
                    && !type.getName().startsWith("java.")) {
                Method foundPrepare = findPrepareMethod(type);
                Method foundBounds = findBoundsMethod(type);
                if (foundPrepare != null && foundBounds != null) {
                    Field[] floatFields = findAnchorFloatFields(type);
                    if (floatFields != null) {
                        trackerField = field;
                        prepareMethod = foundPrepare;
                        boundsMethod = foundBounds;
                        anchorXField = floatFields[0];
                        anchorYField = floatFields[1];
                    }
                }
            }
        }

        if (highlightField == null) {
            return null;
        }
        setAccessible(highlightField);
        setAccessible(spacerField);
        setAccessible(trashIconField);
        setAccessible(cardField);
        setAccessible(trackerField);
        setAccessible(anchorXField);
        setAccessible(anchorYField);
        if (prepareMethod != null) {
            prepareMethod.setAccessible(true);
        }
        if (boundsMethod != null) {
            boundsMethod.setAccessible(true);
        }

        PopupBindings resolved = new PopupBindings(
                popupClass,
                highlightField,
                spacerField,
                trashIconField,
                cardField,
                trackerField,
                prepareMethod,
                boundsMethod,
                anchorXField,
                anchorYField);
        cachedBindings = resolved;
        return resolved;
    }

    private static Method findPrepareMethod(Class<?> type) {
        for (Method method : type.getDeclaredMethods()) {
            Class<?>[] params = method.getParameterTypes();
            if (method.getReturnType() == void.class
                    && params.length == 4
                    && params[0] == Rect.class
                    && params[1] == Rect.class
                    && params[2] == float.class
                    && params[3] == float.class) {
                return method;
            }
        }
        return null;
    }

    private static Method findBoundsMethod(Class<?> type) {
        for (Method method : type.getDeclaredMethods()) {
            if (method.getParameterCount() == 0 && method.getReturnType() == Rect.class) {
                return method;
            }
        }
        return null;
    }

    private static Field[] findAnchorFloatFields(Class<?> type) {
        Field firstFloat = null;
        Field secondFloat = null;
        for (Field field : type.getDeclaredFields()) {
            if (field.getType() == float.class && java.lang.reflect.Modifier.isPublic(
                    field.getModifiers())) {
                if (firstFloat == null) {
                    firstFloat = field;
                } else {
                    secondFloat = field;
                    break;
                }
            }
        }
        if (firstFloat == null || secondFloat == null) {
            return null;
        }
        return new Field[] {firstFloat, secondFloat};
    }

    private static void setAccessible(Field field) {
        if (field != null) {
            field.setAccessible(true);
        }
    }

    private static final class PopupBindings {
        final Class<?> ownerClass;
        final Field highlightField;
        final Field spacerField;
        final Field trashIconField;
        final Field cardField;
        final Field trackerField;
        final Method trackerPrepareMethod;
        final Method trackerBoundsMethod;
        final Field trackerAnchorXField;
        final Field trackerAnchorYField;

        PopupBindings(
                Class<?> ownerClass,
                Field highlightField,
                Field spacerField,
                Field trashIconField,
                Field cardField,
                Field trackerField,
                Method trackerPrepareMethod,
                Method trackerBoundsMethod,
                Field trackerAnchorXField,
                Field trackerAnchorYField) {
            this.ownerClass = ownerClass;
            this.highlightField = highlightField;
            this.spacerField = spacerField;
            this.trashIconField = trashIconField;
            this.cardField = cardField;
            this.trackerField = trackerField;
            this.trackerPrepareMethod = trackerPrepareMethod;
            this.trackerBoundsMethod = trackerBoundsMethod;
            this.trackerAnchorXField = trackerAnchorXField;
            this.trackerAnchorYField = trackerAnchorYField;
        }
    }

    static void resetForTests() {
        activePopupRef.clear();
        ACTIVE_CANDIDATES.clear();
        synchronized (OBSERVED_POPUPS) {
            OBSERVED_POPUPS.clear();
        }
        cachedBindings = null;
    }
}
