package dev.jason.gboardpatches.patches.gboard.features.frostedglass

import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patcher.util.proxy.mutableTypes.MutableClass
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod.Companion.toMutable
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodImplementation
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import dev.jason.gboardpatches.patches.gboard.shared.generated.GboardVersionBindings
import dev.jason.gboardpatches.patches.gboard.shared.addHelperMethodIfMissing
import dev.jason.gboardpatches.patches.gboard.shared.applyEntryLifecycleDelegate
import dev.jason.gboardpatches.patches.gboard.shared.applyVoidExitLifecycleDelegate
import dev.jason.gboardpatches.patches.gboard.shared.findMutableMethodOrThrow
import dev.jason.gboardpatches.patches.gboard.shared.gboardPatchesExtensionCarrierPatch
import dev.jason.gboardpatches.patches.gboard.shared.isMethodReference
import dev.jason.gboardpatches.patches.gboard.shared.isOpcode
import dev.jason.gboardpatches.patches.gboard.shared.methodCallIndices
import dev.jason.gboardpatches.patches.gboard.shared.mutableClass
import dev.jason.gboardpatches.patches.gboard.shared.returnInstructionIndices
import dev.jason.gboardpatches.patches.gboard.shared.runtimeabi.RuntimeAbiCatalog
import dev.jason.gboardpatches.patches.gboard.shared.runtimeabi.RuntimeCallEmitter
import dev.jason.gboardpatches.patches.gboard.shared.runtimeabi.RuntimeCallId
import dev.jason.gboardpatches.patches.shared.Constants.COMPATIBILITY_GBOARD

internal val gboardFrostedGlassLifecyclePatch = bytecodePatch(description = "在 Gboard IME Window lifecycle 加入 Frosted Glass runtime delegate。") {
    compatibleWith(COMPATIBILITY_GBOARD)
    dependsOn(gboardPatchesExtensionCarrierPatch)
    execute {
        // Resolve admitted bindings only when this contribution executes. A sparse build
        // must still be able to load the patch class when Frosted Glass is unselected.
        val onConfigureWindow = GboardVersionBindings.frostedConfigure
        val onWindowShown = GboardVersionBindings.frostedShown
        val onWindowHidden = GboardVersionBindings.frostedHidden
        val modelType = GboardVersionBindings.frostedNavParamsConstructor.ownerDescriptor
        val applyNavBar = GboardVersionBindings.frostedNavApply
        findMutableMethodOrThrow(onWindowShown).addInstructions(0, RuntimeCallEmitter.invoke(RuntimeCallId.FROSTED_GLASS_RUNTIME_ON_INPUT_VIEW_STARTED, "p0 .. p0"))
        findMutableMethodOrThrow(onWindowHidden).applyVoidExitLifecycleDelegate(RuntimeCallId.FROSTED_GLASS_RUNTIME_ON_INPUT_WINDOW_HIDDEN, "p0")
        val configure = findMutableMethodOrThrow(onConfigureWindow)
        val patched = configure.applyFrostedGlassConfigureDelegate()
        if (patched !== configure) {
            val methods = mutableClass(onConfigureWindow.ownerDescriptor).methods
            check(methods.remove(configure) && methods.add(patched)) {
                "Could not replace expanded $FROSTED_CONFIGURE_DESCRIPTOR"
            }
        }
        mutableClass(onConfigureWindow.ownerDescriptor).installComputeInsetsClamp()
        mutableClass(INPUT_VIEW_CLASS).installInputViewPaddingFilter()
        mutableClass(DRAG_CONFIRMATION_POPUP_VIEW_CLASS).installDragPopupAlignment()
        val nav = applyNavBar.resolve(this)
        check(nav.accessFlags and AccessFlags.STATIC.value == 0 && nav.returnType == "V"
            && nav.parameterTypes == listOf("Landroid/view/Window;", modelType))
        GboardVersionBindings.frostedNavParamsConstructor.resolve(this)
        listOf(GboardVersionBindings.frostedNavColor, GboardVersionBindings.frostedNavDivider,
            GboardVersionBindings.frostedNavBody, GboardVersionBindings.frostedNavHeader,
            GboardVersionBindings.frostedNavLight).forEach { binding ->
            val field = binding.resolve(this)
            check(field.accessFlags and AccessFlags.FINAL.value != 0
                && field.accessFlags and AccessFlags.STATIC.value == 0)
        }
        nav.applySeamlessNavBarDelegates(modelType)
    }
}

/**
 * Apps size against {@code onComputeInsets} (InputView frame top), not Window
 * {@code LayoutParams.height}. Clamp after stock IMS computation so a padding rewrite cannot
 * publish a taller interim inset.
 */
internal fun MutableClass.installComputeInsetsClamp() {
    val existing = methods.singleOrNull { method ->
        method.name == COMPUTE_INSETS_NAME
            && method.parameterTypes == listOf(COMPUTE_INSETS_TYPE)
            && method.returnType == "V"
    }
    if (existing != null) {
        existing.applyVoidExitLifecycleDelegate(
            RuntimeCallId.FROSTED_GLASS_RUNTIME_AFTER_COMPUTE_INSETS,
            "p0, p1",
        )
        return
    }
    val superType = superclass
    addHelperMethodIfMissing(
        name = COMPUTE_INSETS_NAME,
        parameterTypes = listOf(COMPUTE_INSETS_TYPE),
        returnType = "V",
        accessFlags = AccessFlags.PUBLIC.value,
        registerCount = 3,
        body = """
            invoke-super {p0, p1}, $superType->$COMPUTE_INSETS_NAME($COMPUTE_INSETS_TYPE)V
            ${RuntimeCallEmitter.invoke(RuntimeCallId.FROSTED_GLASS_RUNTIME_AFTER_COMPUTE_INSETS, "p0, p1")}
            return-void
        """,
    )
}

/**
 * Scale stock InputView bottom padding at write time so measure/layout never see the tall
 * interim that flashes Type.ime() to Gemini on API 14+.
 * Runtime (u32.22): always share one stock snapshot with apply — no orphan/re-seed ratchet.
 */
internal fun MutableClass.installInputViewPaddingFilter() {
    installPaddingFilterOverride(
        name = SET_PADDING_NAME,
        parameterTypes = listOf("I", "I", "I", "I"),
    )
    installPaddingFilterOverride(
        name = SET_PADDING_RELATIVE_NAME,
        parameterTypes = listOf("I", "I", "I", "I"),
    )
}

private fun MutableClass.installPaddingFilterOverride(
    name: String,
    parameterTypes: List<String>,
) {
    val existing = methods.singleOrNull { method ->
        method.name == name
            && method.parameterTypes == parameterTypes
            && method.returnType == "V"
    }
    val filterInvoke = RuntimeCallEmitter.invoke(
        RuntimeCallId.FROSTED_GLASS_RUNTIME_FILTER_INPUT_VIEW_BOTTOM_PADDING,
        "p0, p4",
    )
    if (existing != null) {
        val implementation = existing.implementation
            ?: error("$type->$name has no implementation")
        val abi = RuntimeAbiCatalog.abi(
            RuntimeCallId.FROSTED_GLASS_RUNTIME_FILTER_INPUT_VIEW_BOTTOM_PADDING,
        )
        val instructions = implementation.instructions
        if (instructions.any { it.isMethodReference(abi.reference) }) return
        existing.addInstructions(
            0,
            """
                $filterInvoke
                move-result p4
            """.trimIndent(),
        )
        return
    }
    val superType = superclass
    addHelperMethodIfMissing(
        name = name,
        parameterTypes = parameterTypes,
        returnType = "V",
        accessFlags = AccessFlags.PUBLIC.value,
        registerCount = 6,
        body = """
            $filterInvoke
            move-result p4
            invoke-super {p0, p1, p2, p3, p4}, $superType->$name(IIII)V
            return-void
        """,
    )
}

private const val COMPUTE_INSETS_NAME = "onComputeInsets"
private const val COMPUTE_INSETS_TYPE = "Landroid/inputmethodservice/InputMethodService\$Insets;"
private const val INPUT_VIEW_CLASS =
    "Lcom/google/android/libraries/inputmethod/inputview/InputView;"
private const val DRAG_CONFIRMATION_POPUP_VIEW_CLASS =
    "Lcom/google/android/libraries/inputmethod/widgets/DragConfirmationPopupView;"
private const val SET_PADDING_NAME = "setPadding"
private const val SET_PADDING_RELATIVE_NAME = "setPaddingRelative"

internal fun MutableClass.installDragPopupAlignment() {
    val showMethod = methods.singleOrNull { method ->
        method.accessFlags and AccessFlags.STATIC.value == 0 &&
            method.parameterTypes.size == 7 &&
            method.parameterTypes[0] == "Lcom/google/android/libraries/inputmethod/widgets/SoftKeyboardView;" &&
            method.parameterTypes[1] == "Landroid/view/View;" &&
            method.parameterTypes[2] == "F" &&
            method.parameterTypes[3] == "F"
    } ?: error("Could not find DragConfirmationPopupView show method in $type")
    showMethod.applyEntryLifecycleDelegate(
        RuntimeCallId.FROSTED_GLASS_RUNTIME_DRAG_POPUP_BEGIN_SHOW,
        "p0, p2",
    )

    val viewBoundsMethod = methods.singleOrNull { method ->
        method.accessFlags and AccessFlags.STATIC.value != 0 &&
            method.parameterTypes == listOf("Landroid/view/View;") &&
            method.returnType == "Landroid/graphics/Rect;"
    } ?: error("Could not find DragConfirmationPopupView view-bounds helper in $type")
    viewBoundsMethod.apply {
        val adjustAbi = RuntimeAbiCatalog.abi(
            RuntimeCallId.FROSTED_GLASS_RUNTIME_DRAG_POPUP_ADJUST_RECT,
        )
        val instructions = implementation?.instructions
            ?: error("No instructions in $definingClass->$name")
        if (instructions.none { it.isMethodReference(adjustAbi.reference) }) {
            val returns = returnInstructionIndices().filter {
                instructions[it].isOpcode("RETURN_OBJECT")
            }
            check(returns.isNotEmpty()) { "No RETURN_OBJECT in $definingClass->$name" }
            returns.asReversed().forEach { returnIndex ->
                val resultRegister = (instructions[returnIndex] as OneRegisterInstruction).registerA
                addInstructions(
                    returnIndex,
                    """
                        ${RuntimeCallEmitter.invoke(
                        RuntimeCallId.FROSTED_GLASS_RUNTIME_DRAG_POPUP_ADJUST_RECT,
                        "p0, v$resultRegister",
                    )}
                        move-result-object v$resultRegister
                    """.trimIndent(),
                )
            }
        }
    }

    val onLayoutMethod = methods.singleOrNull { method ->
        method.name == "onLayout" &&
            method.parameterTypes == listOf("Z", "I", "I", "I", "I") &&
            method.returnType == "V"
    } ?: error("Could not find onLayout in $type")
    val afterLayoutAbi = RuntimeAbiCatalog.abi(
        RuntimeCallId.FROSTED_GLASS_RUNTIME_DRAG_POPUP_AFTER_LAYOUT,
    )
    val instructions = onLayoutMethod.implementation?.instructions
        ?: error("No instructions in ${onLayoutMethod.definingClass}->${onLayoutMethod.name}")
    if (instructions.none { it.isMethodReference(afterLayoutAbi.reference) }) {
        val superName = superclass ?: "Landroid/widget/FrameLayout;"
        val superCalls = onLayoutMethod.methodCallIndices(
            superName,
            "onLayout",
            "V",
            listOf("Z", "I", "I", "I", "I"),
        )
        check(superCalls.size == 1) {
            "Expected single super.onLayout in ${onLayoutMethod.definingClass}->${onLayoutMethod.name}"
        }
        onLayoutMethod.addInstructions(
            superCalls.single() + 1,
            RuntimeCallEmitter.invoke(
                RuntimeCallId.FROSTED_GLASS_RUNTIME_DRAG_POPUP_AFTER_LAYOUT,
                "p0",
            ),
        )
    }
}

/** Replaces the applied model at entry and lets the runtime re-style the Window at exit. */
internal fun MutableMethod.applySeamlessNavBarDelegates(
    modelType: String = GboardVersionBindings.frostedNavParamsConstructor.ownerDescriptor,
) {
    val implementation = implementation ?: error("Navigation method has no implementation")
    val instructions = implementation.instructions.toList()
    val entry = RuntimeAbiCatalog.abi(RuntimeCallId.FROSTED_GLASS_RUNTIME_ON_APPLY_NAV_BAR_ENTRY).reference
    if (instructions.any { it.isMethodReference(entry) }) return
    val modelRegister = implementation.registerCount - 1
    check(instructions.any { it.opcode == Opcode.RETURN_VOID }) { "Navigation method has no void exit" }
    check(instructions.none {
        it is OneRegisterInstruction && it.opcode.setsRegister() &&
            (it.registerA == modelRegister || it.opcode.setsWideRegister() && it.registerA + 1 == modelRegister)
    }) { "Navigation model register is overwritten; exit delegate would receive an invalid model" }
    addInstructions(0, navBarEntryDelegate(modelType))
    applyVoidExitLifecycleDelegate(RuntimeCallId.FROSTED_GLASS_RUNTIME_ON_APPLY_NAV_BAR_EXIT, "p2")
}

private fun navBarEntryDelegate(modelType: String) = """
    ${RuntimeCallEmitter.invoke(RuntimeCallId.FROSTED_GLASS_RUNTIME_ON_APPLY_NAV_BAR_ENTRY, "p1, p0, p2")}
    move-result-object p2
    check-cast p2, $modelType
""".trimIndent()

private fun MutableMethod.applyFrostedGlassConfigureDelegate(): MutableMethod {
    val implementation = implementation ?: error("$FROSTED_CONFIGURE_DESCRIPTOR has no implementation")
    if (implementation.registerCount == FROSTED_CONFIGURE_PATCHED_REGISTERS) {
        check(implementation.instructions.count { it.isMethodReference(FROSTED_CONFIGURE_RUNTIME_DESCRIPTOR) } == 1)
        return this
    }
    check(implementation.registerCount == FROSTED_CONFIGURE_STOCK_REGISTERS) {
        "Unexpected register count in $FROSTED_CONFIGURE_DESCRIPTOR: ${implementation.registerCount}"
    }
    val expanded = ImmutableMethod(
        definingClass, name, parameters, returnType, accessFlags, annotations, hiddenApiRestrictions,
        ImmutableMethodImplementation(
            FROSTED_CONFIGURE_PATCHED_REGISTERS,
            implementation.instructions, implementation.tryBlocks, implementation.debugItems,
        ),
    ).toMutable()
    expanded.addInstructions(0, FROSTED_CONFIGURE_ENTRY_COPIES)
    val layoutCalls = expanded.methodCallIndices("Landroid/view/Window;", "setLayout", "V", listOf("I", "I"))
    check(layoutCalls.size == 1) { "Expected exactly one Window.setLayout in $FROSTED_CONFIGURE_DESCRIPTOR" }
    expanded.addInstructions(layoutCalls.single() + 1, FROSTED_CONFIGURE_RUNTIME_DELEGATE)
    return expanded
}

private const val FROSTED_CONFIGURE_STOCK_REGISTERS = 11
private const val FROSTED_CONFIGURE_PATCHED_REGISTERS = 17
private const val FROSTED_CONFIGURE_DESCRIPTOR = "Lphr;->onConfigureWindow(Landroid/view/Window;ZZ)V"
private val FROSTED_CONFIGURE_RUNTIME_DESCRIPTOR =
    RuntimeAbiCatalog.abi(RuntimeCallId.FROSTED_GLASS_RUNTIME_AFTER_CONFIGURE_WINDOW).reference
private val FROSTED_CONFIGURE_ENTRY_COPIES = """
    move-object/from16 v7, p0
    move-object/from16 v8, p1
    move/from16 v9, p2
    move/from16 v10, p3
    move/from16 v11, p2
    move/from16 v12, p3
""".trimIndent()
private val FROSTED_CONFIGURE_RUNTIME_DELEGATE =
    RuntimeCallEmitter.invoke(RuntimeCallId.FROSTED_GLASS_RUNTIME_AFTER_CONFIGURE_WINDOW, "p1, v11, v12")
