package dev.jason.gboardpatches.extension.shiftdelete;

import android.content.Context;
import android.inputmethodservice.InputMethodService;
import android.os.Build;
import android.os.SystemClock;
import android.util.Log;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.inputmethod.InputConnection;

import java.lang.reflect.Array;

import dev.jason.gboardpatches.extension.core.input.GboardEditorActions;
import dev.jason.gboardpatches.extension.settings.GboardPatchesSettings;

/**
 * Entry points for the Shift + Backspace forward-delete adapter. Every method runs on
 * the keyboard's UI thread and holds no keyboard-specific type, view or editor reference.
 *
 * <p>The two host-facing entries, {@link #remapInput} and {@link #onTouchEvent}, never throw.
 * A failed remap switches the feature off for the rest of the process, so a shape change
 * costs the feature instead of every key press.
 */
public final class GboardShiftDeleteRuntime {
    private static final String TAG = "GboardShiftDelete";
    private static final ShiftDeleteSession SESSION = new ShiftDeleteSession();
    private static final ShiftDeleteEnabledCache ENABLED = new ShiftDeleteEnabledCache();

    private static volatile GboardShiftDeleteEventBinding binding;
    private static volatile Throwable failure;

    private GboardShiftDeleteRuntime() {}

    /**
     * Input event entry: returns the event to deliver, a copy with Delete turned into Forward
     * Delete while Shift is held, or the same event for everything else. The result always has
     * the type of {@code event}.
     */
    public static Object remapInput(Object service, Object event) {
        if (event == null || failure != null || !(service instanceof Context context)) return event;
        try {
            if (!isEnabled(context)) return event;
            GboardShiftDeleteEventBinding resolved = bindingFor(event.getClass());
            if (resolved.hardwareEvent.get(event) != null) return event;
            Object data = resolved.entries.get(event);
            if (data == null || Array.getLength(data) != 1) return event;
            Object entry = Array.get(data, 0);
            if (entry == null) return event;
            Object type = resolved.action.get(event);
            if (!(type instanceof Enum<?> kind)) return event;
            String actionName = kind.name();
            int originalCode = resolved.code.getInt(entry);

            updateShiftChordState(actionName, originalCode);
            if (!SESSION.isShiftHeld() || originalCode != ShiftDeleteSession.DELETE) {
                return event;
            }
            if (!"PRESS".equals(actionName) && !"LONG_PRESS".equals(actionName)) {
                return event;
            }

            boolean deleted = false;
            if (service instanceof InputMethodService ims) {
                InputConnection ic = ims.getCurrentInputConnection();
                deleted = tryDirectForwardDelete(ic);
                if (!deleted) {
                    deleted = GboardEditorActions.sendKey(
                            ims,
                            KeyEvent.KEYCODE_FORWARD_DEL,
                            () -> ims.getCurrentInputConnection() == ic);
                }
            }
            Log.i(TAG, "Shift+Backspace action=" + actionName + " deleted=" + deleted);
            Object consumed = copyWithCode(resolved, event, 0);
            if (consumed != null && consumed.getClass() == event.getClass()) {
                return consumed;
            }
            Object mapped = copyWithCode(resolved, event, ShiftDeleteSession.FORWARD_DELETE);
            return mapped != null && mapped.getClass() == event.getClass() ? mapped : event;
        } catch (Throwable error) {
            Log.w(TAG, "Shift+Backspace remap failed; disabling for session", error);
            disable(error);
            return event;
        }
    }

    private static void updateShiftChordState(String actionName, int code) {
        if (code == ShiftDeleteSession.SHIFT_DOWN) {
            if ("DOWN".equals(actionName) || "PRESS".equals(actionName)) {
                SESSION.key("DOWN", ShiftDeleteSession.SHIFT_DOWN);
            }
            return;
        }
        if (code == ShiftDeleteSession.SHIFT_UP) {
            if ("UP".equals(actionName) || "PRESS".equals(actionName)) {
                SESSION.key("UP", ShiftDeleteSession.SHIFT_UP);
            }
            return;
        }
        if (code == KeyEvent.KEYCODE_SHIFT_LEFT || code == KeyEvent.KEYCODE_SHIFT_RIGHT) {
            if ("DOWN".equals(actionName)) {
                SESSION.key("DOWN", ShiftDeleteSession.SHIFT_DOWN);
            } else if ("UP".equals(actionName)) {
                SESSION.key("UP", ShiftDeleteSession.SHIFT_UP);
            }
        }
    }

    private static Object copyWithCode(
            GboardShiftDeleteEventBinding resolved, Object event, int newCode) {
        try {
            return resolved.withCode(event, newCode);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** Keyboard-root touch entry: a new stream or a cancelled one clears a stale Shift. */
    public static void onTouchEvent(MotionEvent event) {
        if (event == null || failure != null) return;
        try {
            onTouch(event.getActionMasked());
        } catch (Throwable error) {
            disable(error);
        }
    }

    /** The error that switched the feature off for this process, or null while it is usable. */
    public static Throwable failure() {
        return failure;
    }

    /** True once the setting has been read as on; locked or unavailable storage reads as off. */
    public static boolean isEnabled(Context context) {
        return ENABLED.get(SystemClock.elapsedRealtime(), () -> GboardPatchesSettings
                .readRuntimeSetting(context, GboardShiftDeleteSettings::enabled, (Boolean) null));
    }

    /** True after the first definite read, whatever its value. */
    public static boolean hasDefiniteSetting() {
        return ENABLED.cached() != null;
    }

    /** Returns the key code to deliver for one soft-key event; call only while enabled. */
    public static int mapKey(String action, int code) {
        return SESSION.key(action, code);
    }

    /** Keyboard-root touch stream: a new stream or a cancelled one clears a stale Shift. */
    public static void onTouch(int actionMasked) {
        if (!SESSION.isShiftHeld()) return;
        if (actionMasked == MotionEvent.ACTION_DOWN || actionMasked == MotionEvent.ACTION_CANCEL) {
            SESSION.cancel();
        }
    }

    /** Drops held state after a failed remap so the next Backspace stays native. */
    public static void reset() {
        SESSION.cancel();
    }

    private static GboardShiftDeleteEventBinding bindingFor(Class<?> eventType)
            throws ReflectiveOperationException {
        GboardShiftDeleteEventBinding current = binding;
        if (current != null && current.eventType() == eventType) return current;
        current = GboardShiftDeleteEventBinding.resolve(eventType);
        binding = current;
        return current;
    }

    static boolean tryDirectForwardDelete(InputConnection ic) {
        if (ic == null) return false;
        try {
            CharSequence selected = ic.getSelectedText(0);
            if (selected != null && selected.length() > 0) {
                return ic.commitText("", 1);
            }
            CharSequence after = ic.getTextAfterCursor(1, 0);
            if (after == null || after.length() == 0) {
                return false;
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                return ic.deleteSurroundingTextInCodePoints(0, 1);
            }
            return ic.deleteSurroundingText(0, 1);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void disable(Throwable error) {
        failure = error;
        SESSION.cancel();
    }
}
