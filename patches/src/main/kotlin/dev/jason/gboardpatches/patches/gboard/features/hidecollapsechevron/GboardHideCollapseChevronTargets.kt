package dev.jason.gboardpatches.patches.gboard.features.hidecollapsechevron

import dev.jason.gboardpatches.patches.gboard.shared.GboardMethodTarget

internal object GboardHideCollapseChevronTargets {
    val onWindowShown = GboardMethodTarget(
        classType = "Lphr;",
        name = "onWindowShown",
        parameterTypes = emptyList(),
        returnType = "V",
    )
    val onStartInputView = GboardMethodTarget(
        classType = "Lphr;",
        name = "onStartInputView",
        parameterTypes = listOf("Landroid/view/inputmethod/EditorInfo;", "Z"),
        returnType = "V",
    )
}
