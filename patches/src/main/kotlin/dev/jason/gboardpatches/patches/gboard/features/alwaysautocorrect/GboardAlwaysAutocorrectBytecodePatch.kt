package dev.jason.gboardpatches.patches.gboard.features.alwaysautocorrect

import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.addInstructionsWithLabels
import app.morphe.patcher.extensions.InstructionExtensions.replaceInstruction
import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod
import app.morphe.patcher.util.smali.ExternalLabel
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.TwoRegisterInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import dev.jason.gboardpatches.patches.gboard.shared.GboardFieldTarget
import dev.jason.gboardpatches.patches.gboard.shared.GboardMethodTarget
import dev.jason.gboardpatches.patches.gboard.shared.applyEntryLifecycleDelegate
import dev.jason.gboardpatches.patches.gboard.shared.findMutableMethodOrThrow
import dev.jason.gboardpatches.patches.gboard.shared.gboardPatchesExtensionCarrierPatch
import dev.jason.gboardpatches.patches.gboard.shared.generated.GboardVersionBindings
import dev.jason.gboardpatches.patches.gboard.shared.isInvoke
import dev.jason.gboardpatches.patches.gboard.shared.isMethodReference
import dev.jason.gboardpatches.patches.gboard.shared.isOpcode
import dev.jason.gboardpatches.patches.gboard.shared.isRegisterOperation
import dev.jason.gboardpatches.patches.gboard.shared.returnInstructionIndices
import dev.jason.gboardpatches.patches.gboard.shared.runtimeabi.RuntimeAbiCatalog
import dev.jason.gboardpatches.patches.gboard.shared.runtimeabi.RuntimeCallEmitter
import dev.jason.gboardpatches.patches.gboard.shared.runtimeabi.RuntimeCallId
import dev.jason.gboardpatches.patches.shared.Constants.COMPATIBILITY_GBOARD

internal val gboardAlwaysAutocorrectBytecodePatch = bytecodePatch(
    description = "為 Gboard 的 EditorInfoUtil、LatinIme 與 PostCorrection 注入 Always Autocorrect 策略委派。",
) {
    compatibleWith(COMPATIBILITY_GBOARD)
    dependsOn(gboardPatchesExtensionCarrierPatch)

    execute {
        findMutableMethodOrThrow(GboardVersionBindings.alwaysAutocorrectImeCreate)
            .applyEntryLifecycleDelegate(
                RuntimeCallId.ALWAYS_AUTOCORRECT_RUNTIME_ON_CREATE,
                "p0 .. p0",
            )
        findMutableMethodOrThrow(GboardVersionBindings.alwaysAutocorrectInputStart)
            .applyEntryLifecycleDelegate(
                RuntimeCallId.ALWAYS_AUTOCORRECT_RUNTIME_ON_INPUT_VIEW_STARTED,
                "p0 .. p1",
            )

        findMutableMethodOrThrow(GboardVersionBindings.alwaysAutocorrectShouldAutocorrect).apply {
            applyBooleanReturnOverrideDelegate(
                editorInfoRegisters = "p0 .. p0",
                returnDelegate = RuntimeCallId.ALWAYS_AUTOCORRECT_RUNTIME_APPLY_SHOULD_AUTO_CORRECT,
            )
        }
        findMutableMethodOrThrow(GboardVersionBindings.alwaysAutocorrectShouldLearn).apply {
            applyBooleanReturnOverrideDelegate(
                editorInfoRegisters = "p0 .. p0",
                returnDelegate = RuntimeCallId.ALWAYS_AUTOCORRECT_RUNTIME_APPLY_SHOULD_LEARN,
            )
        }
        findMutableMethodOrThrow(GboardVersionBindings.alwaysAutocorrectShouldShowSuggestions).apply {
            applyBooleanReturnOverrideDelegate(
                editorInfoRegisters = "p0 .. p0",
                returnDelegate = RuntimeCallId.ALWAYS_AUTOCORRECT_RUNTIME_APPLY_SHOULD_SHOW_SUGGESTIONS,
            )
        }
        findMutableMethodOrThrow(GboardVersionBindings.alwaysAutocorrectPostCorrection).apply {
            applyBooleanReturnOverrideDelegate(
                editorInfoRegisters = "p1 .. p1",
                returnDelegate = RuntimeCallId.ALWAYS_AUTOCORRECT_RUNTIME_APPLY_POST_CORRECTION,
            )
        }

        findMutableMethodOrThrow(GboardVersionBindings.alwaysAutocorrectLatinAutocorrect).apply {
            applyEntryLifecycleDelegate(
                RuntimeCallId.ALWAYS_AUTOCORRECT_RUNTIME_BEGIN_EVAL,
                "p1 .. p1",
            )
            applyAfterBooleanTargetCallDelegate(
                targets = listOf(GboardVersionBindings.alwaysAutocorrectIsTypeNull),
                delegate = RuntimeCallId.ALWAYS_AUTOCORRECT_RUNTIME_BYPASS_TYPE_NULL_GATE,
            )
            applyAfterIntTargetCallDelegate(
                targets = listOf(GboardVersionBindings.alwaysAutocorrectIsPasswordVariation),
                delegate = RuntimeCallId.ALWAYS_AUTOCORRECT_RUNTIME_FILTER_PASSWORD_VARIATION,
            )
            applyAfterBooleanTargetCallDelegate(
                targets = listOf(
                    GboardVersionBindings.alwaysAutocorrectIsNumber,
                    GboardVersionBindings.alwaysAutocorrectIsDatetime,
                    GboardVersionBindings.alwaysAutocorrectIsPhone,
                ),
                delegate = RuntimeCallId.ALWAYS_AUTOCORRECT_RUNTIME_BYPASS_NUMERIC_DATE_TIME_GATE,
            )
            applyOptOutReturnOverrideBetween(
                firstGateTarget = GboardVersionBindings.alwaysAutocorrectIsTypeNull,
                returnDelegate = RuntimeCallId.ALWAYS_AUTOCORRECT_RUNTIME_APPLY_SHOULD_AUTO_CORRECT,
            )
        }
        findMutableMethodOrThrow(GboardVersionBindings.alwaysAutocorrectLatinDecoderParams).apply {
            applyEntryLifecycleDelegate(
                RuntimeCallId.ALWAYS_AUTOCORRECT_RUNTIME_BEGIN_EVAL,
                "p1 .. p1",
            )
            // The first Lobk.C call configures inline autofill eligibility; only decoder flags
            // (following calls) should treat forced email fields as standard autocorrect text.
            applyAfterBooleanTargetCallDelegate(
                targets = listOf(GboardVersionBindings.alwaysAutocorrectIsEmail),
                delegate = RuntimeCallId.ALWAYS_AUTOCORRECT_RUNTIME_BYPASS_EMAIL_DECODER_GATE,
                skipLeadingMatches = 1,
            )
            applyAfterBooleanTargetCallDelegate(
                targets = listOf(
                    GboardVersionBindings.alwaysAutocorrectIsSearchField,
                    GboardVersionBindings.alwaysAutocorrectIsSearchImeAction,
                ),
                delegate = RuntimeCallId.ALWAYS_AUTOCORRECT_RUNTIME_BYPASS_SEARCH_DECODER_GATE,
            )
        }
        findMutableMethodOrThrow(GboardVersionBindings.alwaysAutocorrectLatinActivate).apply {
            applyEntryLifecycleDelegate(
                RuntimeCallId.ALWAYS_AUTOCORRECT_RUNTIME_BEGIN_EVAL,
                "p1 .. p1",
            )
            applyEnterAutocorrectOverride(
                enterField = GboardVersionBindings.alwaysAutocorrectLatinEnterField,
            )
        }
        findMutableMethodOrThrow(GboardVersionBindings.alwaysAutocorrectSpellcheckSentence)
            .applySpellcheckSuppressionGuard(
                RuntimeCallId.ALWAYS_AUTOCORRECT_RUNTIME_SUPPRESS_SENTENCE_SPELLCHECK,
            )
        findMutableMethodOrThrow(GboardVersionBindings.alwaysAutocorrectSpellcheckWord)
            .applySpellcheckSuppressionGuard(
                RuntimeCallId.ALWAYS_AUTOCORRECT_RUNTIME_SUPPRESS_WORD_SPELLCHECK,
            )
        findMutableMethodOrThrow(GboardVersionBindings.alwaysAutocorrectSpellcheckWordsMultiple)
            .applySpellcheckSuppressionGuard(
                RuntimeCallId.ALWAYS_AUTOCORRECT_RUNTIME_SUPPRESS_WORDS_MULTIPLE_SPELLCHECK,
            )
    }
}

internal fun MutableMethod.applyEnterAutocorrectOverride(
    enterField: GboardFieldTarget,
) {
    val abi = RuntimeAbiCatalog.abi(
        RuntimeCallId.ALWAYS_AUTOCORRECT_RUNTIME_APPLY_ENTER_AUTOCORRECT,
    )
    val instructions = implementation?.instructions
        ?: error("No instructions in $definingClass->$name")
    if (instructions.any { it.isMethodReference(abi.reference) }) {
        return
    }
    val iputIndices = instructions.indices.filter { index ->
        instructions[index].isOpcode("IPUT_BOOLEAN") &&
            ((instructions[index] as? ReferenceInstruction)?.reference as? FieldReference)
                ?.let { enterField.matches(it) } == true
    }
    check(iputIndices.isNotEmpty()) {
        "Could not find IPUT_BOOLEAN for ${enterField.reference} in $definingClass->$name"
    }
    iputIndices.asReversed().forEach { iputIndex ->
        val iput = instructions[iputIndex] as TwoRegisterInstruction
        val valueRegister = iput.registerA
        val ownerRegister = iput.registerB
        // Replace IPUT_BOOLEAN in-place so branches reaching the write still evaluate the override.
        replaceInstruction(
            iputIndex,
            RuntimeCallEmitter.invoke(
                RuntimeCallId.ALWAYS_AUTOCORRECT_RUNTIME_APPLY_ENTER_AUTOCORRECT,
                "v$valueRegister",
            ),
        )
        addInstructions(
            iputIndex + 1,
            """
                move-result v$valueRegister
                iput-boolean v$valueRegister, v$ownerRegister, ${enterField.reference}
            """.trimIndent(),
        )
    }
}

internal fun MutableMethod.applySpellcheckSuppressionGuard(
    delegate: RuntimeCallId,
) {
    val abi = RuntimeAbiCatalog.abi(delegate)
    val instructions = implementation?.instructions
        ?: error("No instructions in $definingClass->$name")
    val existing = instructions.count { it.isMethodReference(abi.reference) }
    if (existing > 0) {
        check(existing == 1 && instructions.first().isMethodReference(abi.reference)) {
            "Malformed spellcheck suppression guard in $definingClass->$name"
        }
        return
    }
    addInstructions(0, "nop")
    val continuation = implementation!!.instructions[0]
    addInstructionsWithLabels(
        0,
        """
            ${RuntimeCallEmitter.invoke(delegate, "p0 .. p1")}

            move-result-object v0

            if-eqz v0, :jasondev_continue_spellcheck

            return-object v0
        """.trimIndent(),
        ExternalLabel("jasondev_continue_spellcheck", continuation),
    )
}

internal fun MutableMethod.applyBooleanReturnOverrideDelegate(
    editorInfoRegisters: String,
    returnDelegate: RuntimeCallId,
) {
    applyEntryLifecycleDelegate(
        RuntimeCallId.ALWAYS_AUTOCORRECT_RUNTIME_BEGIN_EVAL,
        editorInfoRegisters,
    )
    val abi = RuntimeAbiCatalog.abi(returnDelegate)
    val instructions = implementation?.instructions
        ?: error("No instructions in $definingClass->$name")
    val returns = returnInstructionIndices().filter { instructions[it].isOpcode("RETURN") }
    check(returns.isNotEmpty()) { "No RETURN in $definingClass->$name" }

    val existing = instructions.count { it.isMethodReference(abi.reference) }
    if (existing > 0) {
        check(existing == returns.size && returns.all { returnIndex ->
            val resultRegister = (instructions[returnIndex] as OneRegisterInstruction).registerA
            val invokeInsn = instructions.getOrNull(returnIndex - 2)
            val isDelegateInvoke = invokeInsn != null &&
                (invokeInsn.isInvoke("INVOKE_STATIC_RANGE", abi.reference, resultRegister) ||
                    invokeInsn.isInvoke("INVOKE_STATIC", abi.reference, resultRegister))
            isDelegateInvoke &&
                instructions.getOrNull(returnIndex - 1)
                    ?.isRegisterOperation("MOVE_RESULT", resultRegister) == true
        }) { "Malformed Always Autocorrect boolean return delegate in $definingClass->$name" }
        return
    }

    returns.asReversed().forEach { returnIndex ->
        val resultRegister = (instructions[returnIndex] as OneRegisterInstruction).registerA
        // Replace RETURN in-place so existing branch labels land on the delegate invocation
        // rather than skipping straight to RETURN.
        replaceInstruction(
            returnIndex,
            RuntimeCallEmitter.invoke(returnDelegate, "v$resultRegister .. v$resultRegister"),
        )
        addInstructions(
            returnIndex + 1,
            """
                move-result v$resultRegister
                return v$resultRegister
            """.trimIndent(),
        )
    }
}

private fun MutableMethod.applyOptOutReturnOverrideBetween(
    firstGateTarget: GboardMethodTarget,
    returnDelegate: RuntimeCallId,
) {
    val abi = RuntimeAbiCatalog.abi(returnDelegate)
    val instructions = implementation?.instructions
        ?: error("No instructions in $definingClass->$name")
    if (instructions.any { it.isMethodReference(abi.reference) }) {
        return
    }
    val firstGateIndex = instructions.indexOfFirst { insn ->
        val ref = (insn as? ReferenceInstruction)?.reference as? MethodReference
        ref != null && firstGateTarget.matches(ref)
    }
    if (firstGateIndex <= 0) {
        return
    }
    val returnsBeforeGate = returnInstructionIndices()
        .filter { it < firstGateIndex && instructions[it].isOpcode("RETURN") }
    // First return (index ~18) guards missing IME_SUPPLIES_AUTO_CORRECTION; subsequent
    // early return before TypeNull checks the locale/app opt-out table (Lgba).
    if (returnsBeforeGate.size < 2) {
        return
    }
    val optOutReturns = returnsBeforeGate.drop(1)
    optOutReturns.asReversed().forEach { returnIndex ->
        val resultRegister = (instructions[returnIndex] as OneRegisterInstruction).registerA
        replaceInstruction(
            returnIndex,
            RuntimeCallEmitter.invoke(returnDelegate, "v$resultRegister .. v$resultRegister"),
        )
        addInstructions(
            returnIndex + 1,
            """
                move-result v$resultRegister
                return v$resultRegister
            """.trimIndent(),
        )
    }
}

internal fun MutableMethod.applyAfterBooleanTargetCallDelegate(
    targets: List<GboardMethodTarget>,
    delegate: RuntimeCallId,
    skipLeadingMatches: Int = 0,
) {
    applyAfterPrimitiveTargetCallDelegate(targets, delegate, skipLeadingMatches)
}

internal fun MutableMethod.applyAfterIntTargetCallDelegate(
    targets: List<GboardMethodTarget>,
    delegate: RuntimeCallId,
    skipLeadingMatches: Int = 0,
) {
    applyAfterPrimitiveTargetCallDelegate(targets, delegate, skipLeadingMatches)
}

private fun MutableMethod.applyAfterPrimitiveTargetCallDelegate(
    targets: List<GboardMethodTarget>,
    delegate: RuntimeCallId,
    skipLeadingMatches: Int,
) {
    val abi = RuntimeAbiCatalog.abi(delegate)
    val instructions = implementation?.instructions
        ?: error("No instructions in $definingClass->$name")
    if (instructions.any { it.isMethodReference(abi.reference) }) {
        return
    }
    val allMatches = instructions.indices.filter { index ->
        val ref = (instructions[index] as? ReferenceInstruction)?.reference as? MethodReference
            ?: return@filter false
        targets.any { target -> target.matches(ref) }
    }
    val insertionPoints = allMatches.drop(skipLeadingMatches)
    check(insertionPoints.isNotEmpty()) {
        "Could not find target calls ${targets.map { it.name }} (skip=$skipLeadingMatches, total=${allMatches.size}) in $definingClass->$name"
    }
    insertionPoints.asReversed().forEach { invokeIndex ->
        val moveResultIndex = invokeIndex + 1
        val resultRegister = (instructions.getOrNull(moveResultIndex) as? OneRegisterInstruction)
            ?.registerA
            ?: error("Expected MOVE_RESULT after call in $definingClass->$name")
        check(instructions[moveResultIndex].isRegisterOperation("MOVE_RESULT", resultRegister)) {
            "Expected MOVE_RESULT after target call at $invokeIndex in $definingClass->$name"
        }
        addInstructions(
            moveResultIndex + 1,
            """
                ${RuntimeCallEmitter.invoke(delegate, "v$resultRegister")}

                move-result v$resultRegister
            """.trimIndent(),
        )
    }
}
