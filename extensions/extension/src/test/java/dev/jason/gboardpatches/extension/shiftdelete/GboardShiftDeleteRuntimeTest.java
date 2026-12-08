package dev.jason.gboardpatches.extension.shiftdelete;

import static dev.jason.gboardpatches.extension.shiftdelete.ShiftDeleteSession.*;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;

import android.view.MotionEvent;
import org.junit.After;
import org.junit.Test;

public class GboardShiftDeleteRuntimeTest {
    @After public void clear() { GboardShiftDeleteRuntime.reset(); }

    @Test public void touchStreamStartOrCancelClearsAShiftWhoseUpNeverArrived() {
        for (int clearing : new int[] {MotionEvent.ACTION_DOWN, MotionEvent.ACTION_CANCEL}) {
            GboardShiftDeleteRuntime.mapKey("DOWN", SHIFT_DOWN);
            assertEquals(FORWARD_DELETE, GboardShiftDeleteRuntime.mapKey("PRESS", DELETE));
            GboardShiftDeleteRuntime.onTouch(clearing);
            assertEquals(DELETE, GboardShiftDeleteRuntime.mapKey("PRESS", DELETE));
        }
    }

    @Test public void otherTouchActionsKeepForwardDeleteAndResetDropsIt() {
        GboardShiftDeleteRuntime.mapKey("DOWN", SHIFT_DOWN);
        GboardShiftDeleteRuntime.onTouch(MotionEvent.ACTION_MOVE);
        GboardShiftDeleteRuntime.onTouch(MotionEvent.ACTION_POINTER_DOWN);
        assertEquals(FORWARD_DELETE, GboardShiftDeleteRuntime.mapKey("PRESS", DELETE));
        GboardShiftDeleteRuntime.reset();
        assertEquals(DELETE, GboardShiftDeleteRuntime.mapKey("PRESS", DELETE));
    }

    @Test public void settingIsUnknownUntilAReadSucceeds() {
        assertEquals(false, GboardShiftDeleteRuntime.hasDefiniteSetting());
    }

    @Test public void hostEntriesPassThroughWhenThereIsNothingToRemap() {
        Object event = new Object();
        assertSame(event, GboardShiftDeleteRuntime.remapInput(new Object(), event));
        assertNull(GboardShiftDeleteRuntime.remapInput(new Object(), null));
        GboardShiftDeleteRuntime.onTouchEvent(null);
        assertNull(GboardShiftDeleteRuntime.failure());
    }

    @Test public void directForwardDeleteUsesInputConnectionDeleteSurrounding() {
        StringBuilder buffer = new StringBuilder("hello world");
        final int cursor = 5;
        android.view.inputmethod.InputConnection ic =
                (android.view.inputmethod.InputConnection) java.lang.reflect.Proxy.newProxyInstance(
                        android.view.inputmethod.InputConnection.class.getClassLoader(),
                        new Class<?>[] { android.view.inputmethod.InputConnection.class },
                        (proxy, method, args) -> {
                            String name = method.getName();
                            if ("getSelectedText".equals(name)) {
                                return null;
                            }
                            if ("getTextAfterCursor".equals(name)) {
                                int len = (Integer) args[0];
                                return buffer.substring(cursor, Math.min(buffer.length(), cursor + len));
                            }
                            if ("deleteSurroundingTextInCodePoints".equals(name)
                                    || "deleteSurroundingText".equals(name)) {
                                int before = (Integer) args[0];
                                int after = (Integer) args[1];
                                if (before == 0 && after == 1 && cursor < buffer.length()) {
                                    buffer.deleteCharAt(cursor);
                                    return true;
                                }
                                return false;
                            }
                            return false;
                        });
        org.junit.Assert.assertTrue(GboardShiftDeleteRuntime.tryDirectForwardDelete(ic));
        assertEquals("helloworld", buffer.toString());
        org.junit.Assert.assertFalse(GboardShiftDeleteRuntime.tryDirectForwardDelete(null));
    }
}
