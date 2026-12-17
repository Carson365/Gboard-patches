package dev.jason.gboardpatches.patches.gboard.features.alwaysautocorrect

import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod.Companion.toMutable
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction21t
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodImplementation
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodParameter
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction11n
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction11x
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction21t
import dev.jason.gboardpatches.patches.gboard.shared.isMethodReference
import dev.jason.gboardpatches.patches.gboard.shared.isOpcode
import dev.jason.gboardpatches.patches.gboard.shared.runtimeabi.RuntimeAbiCatalog
import dev.jason.gboardpatches.patches.gboard.shared.runtimeabi.RuntimeCallId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GboardAlwaysAutocorrectBytecodePatchTest {
    @Test
    fun `boolean return override preserves branch targets onto apply delegate without bypassing`() {
        val impl = ImmutableMethodImplementation(
            2,
            listOf(
                ImmutableInstruction11n(Opcode.CONST_4, 0, 0),
                // Branch directly to final `return v0` at code offset 4 (1 + 3).
                ImmutableInstruction21t(Opcode.IF_EQZ, 1, 3),
                ImmutableInstruction11n(Opcode.CONST_4, 0, 1),
                ImmutableInstruction11x(Opcode.RETURN, 0),
            ),
            emptyList(),
            emptyList(),
        )
        val method = ImmutableMethod(
            "Lobk;",
            "ae",
            listOf(ImmutableMethodParameter("Landroid/view/inputmethod/EditorInfo;", null, null)),
            "Z",
            AccessFlags.PUBLIC.value or AccessFlags.STATIC.value,
            null,
            null,
            impl,
        ).toMutable()

        method.applyBooleanReturnOverrideDelegate(
            editorInfoRegisters = "p0 .. p0",
            returnDelegate = RuntimeCallId.ALWAYS_AUTOCORRECT_RUNTIME_APPLY_SHOULD_AUTO_CORRECT,
        )
        // Idempotent second pass.
        method.applyBooleanReturnOverrideDelegate(
            editorInfoRegisters = "p0 .. p0",
            returnDelegate = RuntimeCallId.ALWAYS_AUTOCORRECT_RUNTIME_APPLY_SHOULD_AUTO_CORRECT,
        )

        val instructions = method.implementation!!.instructions
        val applyRef = RuntimeAbiCatalog.abi(
            RuntimeCallId.ALWAYS_AUTOCORRECT_RUNTIME_APPLY_SHOULD_AUTO_CORRECT,
        ).reference
        val applyIndex = instructions.indexOfFirst { it.isMethodReference(applyRef) }
        assertTrue(applyIndex >= 0)
        assertEquals(1, instructions.count { it.isMethodReference(applyRef) })

        val branch = instructions.filterIsInstance<BuilderInstruction21t>().single()
        val targetIndex = branch.target.location.index
        assertEquals(applyIndex, targetIndex)
        assertFalse(instructions[targetIndex].isOpcode("RETURN"))
    }
}
