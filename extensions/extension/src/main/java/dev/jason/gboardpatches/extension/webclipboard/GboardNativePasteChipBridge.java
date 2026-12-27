package dev.jason.gboardpatches.extension.webclipboard;

import android.content.Context;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import java.lang.ref.WeakReference;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Directly pushes text and image clip items into Gboard's internal AutoPasteSuggestionHelper
 * pipeline ({@code Lfqx;} / {@code Lfpi;}) without modifying Android's system primary clipboard.
 */
public final class GboardNativePasteChipBridge {
    private static final String TAG = "GboardWebClipboard";
    private static final long PENDING_CHIP_TTL_MS = 90_000L;
    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());
    private static final Object LOCK = new Object();

    private static volatile WeakReference<Object> activeHandlerRef = new WeakReference<>(null);
    private static PendingChip pendingChip;
    private static final AtomicReference<ChipSink> CHIP_SINK_FOR_TESTS = new AtomicReference<>();

    interface ChipSink {
        void onChipDispatched(String text, Uri imageUri, String mimeType, long tsMs);
    }

    private static final class PendingChip {
        final String text;
        final Uri imageUri;
        final String mimeType;
        final long clipId;
        final long tsMs;
        final long expiresAtElapsedMs;

        PendingChip(
                String text,
                Uri imageUri,
                String mimeType,
                long clipId,
                long tsMs,
                long expiresAtElapsedMs) {
            this.text = text;
            this.imageUri = imageUri;
            this.mimeType = mimeType == null ? "" : mimeType;
            this.clipId = clipId;
            this.tsMs = tsMs;
            this.expiresAtElapsedMs = expiresAtElapsedMs;
        }

        boolean isExpired(long nowElapsedMs) {
            return nowElapsedMs > expiresAtElapsedMs;
        }
    }

    private GboardNativePasteChipBridge() {
    }

    public static void onClipboardHandlerCreated(Object handler) {
        if (handler == null) {
            return;
        }
        activeHandlerRef = new WeakReference<>(handler);
    }

    public static void onAutoPasteReady(Object handler) {
        if (handler == null) {
            return;
        }
        activeHandlerRef = new WeakReference<>(handler);
        PendingChip toDispatch = consumePendingIfReady(handler);
        if (toDispatch != null) {
            dispatchOnMain(handler, toDispatch);
        }
    }

    public static void pushTextChip(Context context, String text, long tsMs) {
        if (text == null || text.isEmpty()) {
            return;
        }
        long nowMs = tsMs > 0L ? tsMs : System.currentTimeMillis();
        long clipId = ClipboardSyncService.nextMonotonicClipTimestampMs(nowMs);
        queueOrDispatch(new PendingChip(
                text,
                null,
                "",
                clipId,
                nowMs,
                SystemClock.elapsedRealtime() + PENDING_CHIP_TTL_MS));
    }

    public static void pushImageChip(Context context, Uri imageUri, String mimeType, long tsMs) {
        if (imageUri == null) {
            return;
        }
        long nowMs = tsMs > 0L ? tsMs : System.currentTimeMillis();
        long clipId = ClipboardSyncService.nextMonotonicClipTimestampMs(nowMs);
        String resolvedMime = (mimeType == null || mimeType.trim().isEmpty())
                ? WebClipboardMediaStore.MIME_PNG
                : mimeType.trim();
        queueOrDispatch(new PendingChip(
                null,
                imageUri,
                resolvedMime,
                clipId,
                nowMs,
                SystemClock.elapsedRealtime() + PENDING_CHIP_TTL_MS));
    }

    private static void queueOrDispatch(PendingChip chip) {
        ChipSink sink = CHIP_SINK_FOR_TESTS.get();
        if (sink != null) {
            sink.onChipDispatched(chip.text, chip.imageUri, chip.mimeType, chip.tsMs);
            return;
        }
        synchronized (LOCK) {
            pendingChip = chip;
        }
        Object handler = activeHandlerRef.get();
        if (handler != null && GboardWebClipboardCaptureBootstrap.isWindowVisible()) {
            PendingChip readyChip = consumePendingIfReady(handler);
            if (readyChip != null) {
                dispatchOnMain(handler, readyChip);
            }
        }
    }

    private static PendingChip consumePendingIfReady(Object handler) {
        if (!hasAutoPasteHelperAttached(handler)) {
            return null;
        }
        long nowElapsed = SystemClock.elapsedRealtime();
        synchronized (LOCK) {
            PendingChip chip = pendingChip;
            if (chip == null) {
                return null;
            }
            if (chip.isExpired(nowElapsed)) {
                pendingChip = null;
                return null;
            }
            pendingChip = null;
            return chip;
        }
    }

    private static boolean hasAutoPasteHelperAttached(Object handler) {
        if (handler == null) {
            return false;
        }
        try {
            // Lfqx;->k:Lfpi; (AutoPasteSuggestionHelper)
            Field kField = findField(handler.getClass(), "k");
            if (kField != null && kField.get(handler) != null) {
                return true;
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static void dispatchOnMain(Object handler, PendingChip chip) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            dispatchInternal(handler, chip);
            return;
        }
        MAIN_HANDLER.post(() -> dispatchInternal(handler, chip));
    }

    private static void dispatchInternal(Object handler, PendingChip chip) {
        if (handler == null || chip == null) {
            return;
        }
        try {
            if (!hasAutoPasteHelperAttached(handler)) {
                synchronized (LOCK) {
                    if (pendingChip == null && !chip.isExpired(SystemClock.elapsedRealtime())) {
                        pendingChip = chip;
                    }
                }
                return;
            }
            Method hMethod = findSingleArgMethodByName(handler.getClass(), "h");
            Method iMethod = findImmutableListDispatchMethod(handler.getClass());
            if (hMethod == null || iMethod == null) {
                Log.w(TAG, "Unable to locate Gboard native paste chip dispatch methods");
                return;
            }
            Class<?> clipItemClass = hMethod.getParameterTypes()[0];
            Constructor<?> builderCtor = findClipItemBuilderConstructor(clipItemClass);
            if (builderCtor == null) {
                Log.w(TAG, "Unable to locate ClipItem(Builder) constructor");
                return;
            }
            Class<?> builderClass = builderCtor.getParameterTypes()[0];
            Constructor<?> builderZeroArg = builderClass.getDeclaredConstructor();
            builderZeroArg.setAccessible(true);
            Object builder = builderZeroArg.newInstance();

            Field idField = findField(builderClass, "a");
            if (idField != null && idField.getType() == long.class) {
                idField.setLong(builder, chip.clipId);
            }
            Field instantField = findField(builderClass, "b");
            if (instantField != null) {
                Object instant = instantField.getType()
                        .getMethod("ofEpochMilli", long.class)
                        .invoke(null, chip.tsMs);
                instantField.set(builder, instant);
            }
            invokeBuilderInt(builderClass, builder, "d", 0);
            invokeBuilderBoolean(builderClass, builder, "c", false);

            if (chip.text != null && !chip.text.isEmpty()) {
                invokeBuilderString(builderClass, builder, "f", chip.text);
                invokeBuilderString(builderClass, builder, "b", "");
            } else if (chip.imageUri != null) {
                invokeBuilderUri(builderClass, builder, "g", chip.imageUri);
                invokeBuilderString(builderClass, builder, "e", chip.mimeType);
            } else {
                return;
            }

            builderCtor.setAccessible(true);
            Object clipItem = builderCtor.newInstance(builder);
            Class<?> listType = iMethod.getParameterTypes()[0];
            Method singleListMethod = listType.getMethod("r", Object.class);
            Object singleList = singleListMethod.invoke(null, clipItem);
            if (!dispatchDirectToAutoPasteHelper(handler, singleList)) {
                iMethod.setAccessible(true);
                iMethod.invoke(handler, singleList);
            }
        } catch (Throwable t) {
            Log.w(TAG, "Failed to dispatch native paste chip", t);
        }
    }

    private static boolean dispatchDirectToAutoPasteHelper(Object handler, Object singleList) {
        if (handler == null || singleList == null) {
            return false;
        }
        try {
            Field kField = findField(handler.getClass(), "k");
            Object autoPasteHelper = kField != null ? kField.get(handler) : null;
            if (autoPasteHelper == null) {
                return false;
            }
            Class<?> helperClass = autoPasteHelper.getClass();
            Field jField = findField(helperClass, "j");
            Field mField = findField(helperClass, "m");
            Field rField = findField(helperClass, "r");
            Method cMethod = findZeroArgVoidMethodByName(helperClass, "c");
            Method jMethod = findZeroArgVoidMethodByName(helperClass, "j");
            if (jField == null || mField == null || rField == null
                    || cMethod == null || jMethod == null) {
                return false;
            }
            jField.setAccessible(true);
            mField.setAccessible(true);
            rField.setAccessible(true);
            cMethod.setAccessible(true);
            jMethod.setAccessible(true);
            jField.set(autoPasteHelper, singleList);
            mField.setBoolean(autoPasteHelper, false);
            rField.setBoolean(autoPasteHelper, false);
            cMethod.invoke(autoPasteHelper);
            jMethod.invoke(autoPasteHelper);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static Method findZeroArgVoidMethodByName(Class<?> owner, String name) {
        Class<?> cur = owner;
        while (cur != null && cur != Object.class) {
            for (Method method : cur.getDeclaredMethods()) {
                if (name.equals(method.getName())
                        && method.getParameterCount() == 0
                        && method.getReturnType() == void.class) {
                    return method;
                }
            }
            cur = cur.getSuperclass();
        }
        return null;
    }

    private static Method findSingleArgMethodByName(Class<?> owner, String name) {
        Class<?> cur = owner;
        while (cur != null && cur != Object.class) {
            for (Method method : cur.getDeclaredMethods()) {
                if (name.equals(method.getName())
                        && method.getParameterCount() == 1
                        && !method.getParameterTypes()[0].isPrimitive()) {
                    return method;
                }
            }
            cur = cur.getSuperclass();
        }
        return null;
    }

    private static Method findImmutableListDispatchMethod(Class<?> owner) {
        Class<?> cur = owner;
        while (cur != null && cur != Object.class) {
            for (Method method : cur.getDeclaredMethods()) {
                if ("i".equals(method.getName())
                        && method.getParameterCount() == 1
                        && List.class.isAssignableFrom(method.getParameterTypes()[0])) {
                    return method;
                }
            }
            cur = cur.getSuperclass();
        }
        return null;
    }

    private static Constructor<?> findClipItemBuilderConstructor(Class<?> clipItemClass) {
        for (Constructor<?> ctor : clipItemClass.getDeclaredConstructors()) {
            if (ctor.getParameterCount() == 1
                    && !ctor.getParameterTypes()[0].isPrimitive()) {
                return ctor;
            }
        }
        return null;
    }

    private static Field findField(Class<?> owner, String name) {
        Class<?> cur = owner;
        while (cur != null && cur != Object.class) {
            try {
                Field field = cur.getDeclaredField(name);
                if (!Modifier.isStatic(field.getModifiers())) {
                    field.setAccessible(true);
                    return field;
                }
            } catch (NoSuchFieldException ignored) {
            }
            cur = cur.getSuperclass();
        }
        return null;
    }

    private static void invokeBuilderString(
            Class<?> cls, Object instance, String methodName, String arg) throws Exception {
        Method m = cls.getDeclaredMethod(methodName, String.class);
        m.setAccessible(true);
        m.invoke(instance, arg);
    }

    private static void invokeBuilderInt(
            Class<?> cls, Object instance, String methodName, int arg) throws Exception {
        Method m = cls.getDeclaredMethod(methodName, int.class);
        m.setAccessible(true);
        m.invoke(instance, arg);
    }

    private static void invokeBuilderBoolean(
            Class<?> cls, Object instance, String methodName, boolean arg) throws Exception {
        Method m = cls.getDeclaredMethod(methodName, boolean.class);
        m.setAccessible(true);
        m.invoke(instance, arg);
    }

    private static void invokeBuilderUri(
            Class<?> cls, Object instance, String methodName, Uri arg) throws Exception {
        Method m = cls.getDeclaredMethod(methodName, Uri.class);
        m.setAccessible(true);
        m.invoke(instance, arg);
    }

    static void setChipSinkForTests(ChipSink sink) {
        CHIP_SINK_FOR_TESTS.set(sink);
    }

    static void resetForTests() {
        CHIP_SINK_FOR_TESTS.set(null);
        synchronized (LOCK) {
            pendingChip = null;
        }
        activeHandlerRef = new WeakReference<>(null);
    }
}
