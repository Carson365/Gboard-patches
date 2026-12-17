package dev.jason.gboardpatches.extension.alwaysautocorrect;

import android.content.Context;
import android.view.inputmethod.EditorInfo;

import java.lang.ref.WeakReference;

import dev.jason.gboardpatches.extension.settings.GboardPatchesFeatureAvailability;

/**
 * Runtime delegate invoked from injected Gboard EditorInfoUtil, LatinIme, and PostCorrection hooks.
 */
public final class GboardAlwaysAutocorrectRuntime {
    private static final ThreadLocal<EditorInfo> THREAD_EDITOR_INFO = new ThreadLocal<>();
    private static volatile WeakReference<Context> appContextRef = new WeakReference<>(null);
    private static volatile WeakReference<EditorInfo> lastEditorInfoRef = new WeakReference<>(null);

    private GboardAlwaysAutocorrectRuntime() {
    }

    public static void onCreate(Object contextObj) {
        rememberContext(contextObj);
    }

    public static void onInputViewStarted(Object serviceObj, Object editorInfoObj) {
        rememberContext(serviceObj);
        if (editorInfoObj instanceof EditorInfo info) {
            lastEditorInfoRef = new WeakReference<>(info);
        }
    }

    public static void beginEval(Object editorInfoObj) {
        if (editorInfoObj instanceof EditorInfo info) {
            THREAD_EDITOR_INFO.set(info);
            lastEditorInfoRef = new WeakReference<>(info);
        }
    }

    public static boolean applyShouldAutoCorrect(boolean stockResult) {
        if (stockResult) {
            return true;
        }
        GboardAlwaysAutocorrectSettings.Snapshot snapshot = loadActiveSnapshot();
        if (snapshot == null) {
            return false;
        }
        return GboardAlwaysAutocorrectPolicy.shouldForceAutocorrect(
                snapshot, resolveCurrentEditorInfo());
    }

    public static boolean applyShouldAutoCorrectLearning(boolean stockResult) {
        if (stockResult) {
            return true;
        }
        GboardAlwaysAutocorrectSettings.Snapshot snapshot = loadActiveSnapshot();
        if (snapshot == null) {
            return false;
        }
        return GboardAlwaysAutocorrectPolicy.shouldForceLearning(
                snapshot, resolveCurrentEditorInfo());
    }

    public static boolean applyShouldShowSuggestions(boolean stockResult) {
        if (stockResult) {
            return true;
        }
        GboardAlwaysAutocorrectSettings.Snapshot snapshot = loadActiveSnapshot();
        if (snapshot == null) {
            return false;
        }
        return GboardAlwaysAutocorrectPolicy.shouldForceSuggestions(
                snapshot, resolveCurrentEditorInfo());
    }

    public static boolean applyShouldActivatePostCorrection(boolean stockResult) {
        if (stockResult) {
            return true;
        }
        GboardAlwaysAutocorrectSettings.Snapshot snapshot = loadActiveSnapshot();
        if (snapshot == null) {
            return false;
        }
        return GboardAlwaysAutocorrectPolicy.shouldForceAutocorrect(
                snapshot, resolveCurrentEditorInfo());
    }

    public static boolean applyBypassTypeNullGate(boolean stockIsClassText) {
        if (stockIsClassText) {
            return true;
        }
        GboardAlwaysAutocorrectSettings.Snapshot snapshot = loadActiveSnapshot();
        if (snapshot == null) {
            return false;
        }
        return GboardAlwaysAutocorrectPolicy.shouldBypassNonTextClassGate(
                snapshot, resolveCurrentEditorInfo());
    }

    public static boolean applyBypassNumericDateTimeGate(boolean blockedByStock) {
        if (!blockedByStock) {
            return false;
        }
        GboardAlwaysAutocorrectSettings.Snapshot snapshot = loadActiveSnapshot();
        if (snapshot == null) {
            return true;
        }
        EditorInfo editorInfo = resolveCurrentEditorInfo();
        boolean bypass = GboardAlwaysAutocorrectPolicy.shouldBypassNumericDateTimeGate(
                snapshot, editorInfo)
                || GboardAlwaysAutocorrectPolicy.shouldBypassPasswordGate(snapshot, editorInfo);
        return !bypass;
    }

    public static int filterPasswordVariationGate(int stockVariation) {
        GboardAlwaysAutocorrectSettings.Snapshot snapshot = loadActiveSnapshot();
        if (snapshot != null && GboardAlwaysAutocorrectPolicy.shouldBypassPasswordGate(
                snapshot, resolveCurrentEditorInfo())) {
            return 0;
        }
        return stockVariation;
    }

    public static boolean applyBypassEmailDecoderGate(boolean stockIsEmail) {
        if (!stockIsEmail) {
            return false;
        }
        GboardAlwaysAutocorrectSettings.Snapshot snapshot = loadActiveSnapshot();
        if (snapshot == null) {
            return true;
        }
        return !GboardAlwaysAutocorrectPolicy.shouldBypassEmailDecoderGate(
                snapshot, resolveCurrentEditorInfo());
    }

    public static boolean applyBypassSearchDecoderGate(boolean stockIsSearch) {
        if (!stockIsSearch) {
            return false;
        }
        GboardAlwaysAutocorrectSettings.Snapshot snapshot = loadActiveSnapshot();
        if (snapshot == null) {
            return true;
        }
        return !GboardAlwaysAutocorrectPolicy.shouldBypassSearchDecoderGate(
                snapshot, resolveCurrentEditorInfo());
    }

    private static void rememberContext(Object candidate) {
        if (candidate instanceof Context ctx) {
            Context app = ctx.getApplicationContext();
            appContextRef = new WeakReference<>(app != null ? app : ctx);
        }
    }

    private static EditorInfo resolveCurrentEditorInfo() {
        EditorInfo info = THREAD_EDITOR_INFO.get();
        return info != null ? info : lastEditorInfoRef.get();
    }

    private static GboardAlwaysAutocorrectSettings.Snapshot loadActiveSnapshot() {
        try {
            Context context = appContextRef.get();
            if (context == null || !GboardPatchesFeatureAvailability.hasFeature(
                    context, GboardPatchesFeatureAvailability.FEATURE_ALWAYS_AUTOCORRECT)) {
                return null;
            }
            return GboardAlwaysAutocorrectSettings.read(context);
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static void resetForTests() {
        THREAD_EDITOR_INFO.remove();
        appContextRef = new WeakReference<>(null);
        lastEditorInfoRef = new WeakReference<>(null);
    }
}
