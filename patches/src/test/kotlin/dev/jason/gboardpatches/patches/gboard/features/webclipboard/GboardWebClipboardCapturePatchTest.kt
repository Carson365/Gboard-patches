package dev.jason.gboardpatches.patches.gboard.features.webclipboard

import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod.Companion.toMutable
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodImplementation
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodParameter
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction10x
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction11n
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction11x
import dev.jason.gboardpatches.patches.gboard.shared.isMethodReference
import dev.jason.gboardpatches.patches.gboard.shared.runtimeabi.RuntimeAbiCatalog
import dev.jason.gboardpatches.patches.gboard.shared.runtimeabi.RuntimeCallId
import java.nio.file.Files
import java.nio.file.Path
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GboardWebClipboardCapturePatchTest {
    @Test
    fun `fqr h delete utils patch uses range invoke for high registers and adds before plus after hooks`() {
        val impl = ImmutableMethodImplementation(
            20,
            listOf(
                ImmutableInstruction11n(Opcode.CONST_4, 0, 0),
                ImmutableInstruction10x(Opcode.RETURN_VOID),
            ),
            emptyList(),
            emptyList(),
        )
        val method = ImmutableMethod(
            "Lfqr;",
            "h",
            listOf(
                ImmutableMethodParameter("Landroid/content/Context;", null, null),
                ImmutableMethodParameter("Ljava/util/List;", null, null),
            ),
            "V",
            AccessFlags.PUBLIC.value or AccessFlags.STATIC.value,
            null,
            null,
            impl,
        ).toMutable()

        method.applyClipboardDeleteUtilsCapture()
        // Idempotent second pass.
        method.applyClipboardDeleteUtilsCapture()

        val instructions = method.implementation!!.instructions
        val beforeRef = RuntimeAbiCatalog.abi(
            RuntimeCallId.WEB_CLIPBOARD_CAPTURE_BOOTSTRAP_BEFORE_CLIPBOARD_CLIPS_DELETED,
        ).reference
        val afterRef = RuntimeAbiCatalog.abi(
            RuntimeCallId.WEB_CLIPBOARD_CAPTURE_BOOTSTRAP_AFTER_CLIPBOARD_CLIPS_DELETED,
        ).reference

        assertEquals(1, instructions.count { it.isMethodReference(beforeRef) })
        assertEquals(1, instructions.count { it.isMethodReference(afterRef) })
        assertTrue(instructions.first().isMethodReference(beforeRef))
        assertEquals(Opcode.INVOKE_STATIC_RANGE, instructions.first().opcode)
        assertTrue(instructions[instructions.size - 2].isMethodReference(afterRef))
        assertEquals(Opcode.RETURN_VOID, instructions.last().opcode)
    }

    @Test
    fun `clipboard provider update adds before entry and after before every int return`() {
        val impl = ImmutableMethodImplementation(
            10,
            listOf(
                ImmutableInstruction11n(Opcode.CONST_4, 0, 0),
                ImmutableInstruction11x(Opcode.RETURN, 0),
                ImmutableInstruction11n(Opcode.CONST_4, 1, 1),
                ImmutableInstruction11x(Opcode.RETURN, 1),
            ),
            emptyList(),
            emptyList(),
        )
        val method = ImmutableMethod(
            "Lcom/google/android/apps/inputmethod/libs/clipboard/ClipboardContentProvider;",
            "update",
            listOf(
                ImmutableMethodParameter("Landroid/net/Uri;", null, null),
                ImmutableMethodParameter("Landroid/content/ContentValues;", null, null),
                ImmutableMethodParameter("Ljava/lang/String;", null, null),
                ImmutableMethodParameter("[Ljava/lang/String;", null, null),
            ),
            "I",
            AccessFlags.PUBLIC.value or AccessFlags.FINAL.value,
            null,
            null,
            impl,
        ).toMutable()

        method.applyClipboardProviderUpdateCapture()
        method.applyClipboardProviderUpdateCapture()

        val instructions = method.implementation!!.instructions
        val beforeRef = RuntimeAbiCatalog.abi(
            RuntimeCallId.WEB_CLIPBOARD_CAPTURE_BOOTSTRAP_BEFORE_CLIPBOARD_PROVIDER_UPDATE,
        ).reference
        val afterRef = RuntimeAbiCatalog.abi(
            RuntimeCallId.WEB_CLIPBOARD_CAPTURE_BOOTSTRAP_AFTER_CLIPBOARD_PROVIDER_UPDATE,
        ).reference

        assertEquals(1, instructions.count { it.isMethodReference(beforeRef) })
        assertEquals(2, instructions.count { it.isMethodReference(afterRef) })
        assertTrue(instructions.first().isMethodReference(beforeRef))
        instructions.indices.filter { instructions[it].opcode == Opcode.RETURN }.forEach { retIdx ->
            assertTrue(instructions[retIdx - 1].isMethodReference(afterRef))
        }
    }

    @Test
    fun `clipboard provider delete adds before entry and after before every int return`() {
        val impl = ImmutableMethodImplementation(
            8,
            listOf(
                ImmutableInstruction11n(Opcode.CONST_4, 0, 1),
                ImmutableInstruction11x(Opcode.RETURN, 0),
            ),
            emptyList(),
            emptyList(),
        )
        val method = ImmutableMethod(
            "Lcom/google/android/apps/inputmethod/libs/clipboard/ClipboardContentProvider;",
            "delete",
            listOf(
                ImmutableMethodParameter("Landroid/net/Uri;", null, null),
                ImmutableMethodParameter("Ljava/lang/String;", null, null),
                ImmutableMethodParameter("[Ljava/lang/String;", null, null),
            ),
            "I",
            AccessFlags.PUBLIC.value or AccessFlags.FINAL.value,
            null,
            null,
            impl,
        ).toMutable()

        method.applyClipboardProviderDeleteCapture()
        method.applyClipboardProviderDeleteCapture()

        val instructions = method.implementation!!.instructions
        val beforeRef = RuntimeAbiCatalog.abi(
            RuntimeCallId.WEB_CLIPBOARD_CAPTURE_BOOTSTRAP_BEFORE_CLIPBOARD_PROVIDER_DELETE,
        ).reference
        val afterRef = RuntimeAbiCatalog.abi(
            RuntimeCallId.WEB_CLIPBOARD_CAPTURE_BOOTSTRAP_AFTER_CLIPBOARD_PROVIDER_DELETE,
        ).reference

        assertEquals(1, instructions.count { it.isMethodReference(beforeRef) })
        assertEquals(1, instructions.count { it.isMethodReference(afterRef) })
        assertTrue(instructions.first().isMethodReference(beforeRef))
        assertTrue(instructions[instructions.size - 2].isMethodReference(afterRef))
        assertEquals(Opcode.RETURN, instructions.last().opcode)
    }

    @Test
    fun `capture patch source uses range invoke for delete utils and hooks window lifecycle`() {
        val source = Files.readString(
            Path.of(
                "src/main/kotlin/dev/jason/gboardpatches/patches/gboard/features/" +
                    "webclipboard/GboardWebClipboardCapturePatch.kt",
            ),
        )
        assertFalse(source.contains("\"p0, p1\""))
        assertTrue(source.contains("\"p0 .. p1\""))
        assertTrue(source.contains("GboardVersionBindings.frostedShown"))
        assertTrue(source.contains("GboardVersionBindings.frostedHidden"))
    }
}
