package dev.jason.gboardpatches.extension.alwaysautocorrect;

import android.content.Context;
import android.view.inputmethod.EditorInfo;
import android.view.textservice.SentenceSuggestionsInfo;
import android.view.textservice.SuggestionsInfo;
import android.view.textservice.TextInfo;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;

import dev.jason.gboardpatches.extension.flagsettings.GboardFlagRuntimeContext;
import dev.jason.gboardpatches.extension.settings.GboardPatchesFeatureAvailability;

/**
 * Runtime delegate invoked from injected Gboard EditorInfoUtil, LatinIme, PostCorrection, and
 * SpellCheckerSession hooks.
 */
public final class GboardAlwaysAutocorrectRuntime {
    private static final String[] EMPTY_SUGGESTIONS = new String[0];
    private static final SuggestionsInfo[] EMPTY_SENTENCE_SUGGESTIONS_INFO =
            new SuggestionsInfo[0];
    private static final int[] EMPTY_OFFSETS = new int[0];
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

    public static boolean applyForceEnterAutocorrect(boolean stockAcceptOnEnter) {
        if (stockAcceptOnEnter) {
            return true;
        }
        GboardAlwaysAutocorrectSettings.Snapshot snapshot = loadActiveSnapshot();
        if (snapshot == null) {
            return false;
        }
        return GboardAlwaysAutocorrectPolicy.shouldForceEnterAutocorrect(
                snapshot, resolveCurrentEditorInfo());
    }

    public static SentenceSuggestionsInfo[] maybeSuppressSentenceSpellcheck(
            Object session, TextInfo[] textInfos) {
        GboardAlwaysAutocorrectSettings.Snapshot snapshot = loadActiveSnapshotForSession(session);
        if (!GboardAlwaysAutocorrectPolicy.shouldSuppressSpellcheckPopup(snapshot)) {
            return null;
        }
        int length = textInfos == null ? 0 : textInfos.length;
        SentenceSuggestionsInfo[] clean = new SentenceSuggestionsInfo[length];
        for (int i = 0; i < length; i++) {
            clean[i] = new SentenceSuggestionsInfo(
                    EMPTY_SENTENCE_SUGGESTIONS_INFO, EMPTY_OFFSETS, EMPTY_OFFSETS);
        }
        return clean;
    }

    public static SuggestionsInfo maybeSuppressWordSpellcheck(Object session, TextInfo textInfo) {
        GboardAlwaysAutocorrectSettings.Snapshot snapshot = loadActiveSnapshotForSession(session);
        if (!GboardAlwaysAutocorrectPolicy.shouldSuppressSpellcheckPopup(snapshot)) {
            return null;
        }
        return cleanSuggestionsInfo(textInfo);
    }

    public static SuggestionsInfo[] maybeSuppressWordSpellcheckMultiple(
            Object session, TextInfo[] textInfos) {
        GboardAlwaysAutocorrectSettings.Snapshot snapshot = loadActiveSnapshotForSession(session);
        if (!GboardAlwaysAutocorrectPolicy.shouldSuppressSpellcheckPopup(snapshot)) {
            return null;
        }
        int length = textInfos == null ? 0 : textInfos.length;
        SuggestionsInfo[] clean = new SuggestionsInfo[length];
        for (int i = 0; i < length; i++) {
            clean[i] = cleanSuggestionsInfo(textInfos[i]);
        }
        return clean;
    }

    private static SuggestionsInfo cleanSuggestionsInfo(TextInfo textInfo) {
        SuggestionsInfo info = new SuggestionsInfo(
                SuggestionsInfo.RESULT_ATTR_IN_THE_DICTIONARY, EMPTY_SUGGESTIONS);
        if (textInfo != null) {
            info.setCookieAndSequence(textInfo.getCookie(), textInfo.getSequence());
        }
        return info;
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
        return loadActiveSnapshotForContext(appContextRef.get());
    }

    private static GboardAlwaysAutocorrectSettings.Snapshot loadActiveSnapshotForSession(
            Object session) {
        Context context = appContextRef.get();
        if (context == null && session != null) {
            context = extractSessionContext(session);
        }
        if (context == null) {
            context = GboardFlagRuntimeContext.resolveContext();
        }
        if (context != null) {
            rememberContext(context);
        }
        return loadActiveSnapshotForContext(context);
    }

    private static Context extractSessionContext(Object session) {
        try {
            Field contextField = session.getClass().getDeclaredField("j");
            contextField.setAccessible(true);
            Object candidate = contextField.get(session);
            if (candidate instanceof Context ctx) {
                return ctx;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static GboardAlwaysAutocorrectSettings.Snapshot loadActiveSnapshotForContext(
            Context context) {
        try {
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
