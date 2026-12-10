package dev.jason.gboardpatches.patches.gboard.features.hidecollapsechevron

import app.morphe.patcher.patch.bytecodePatch
import dev.jason.gboardpatches.patches.gboard.shared.applyEntryLifecycleDelegate
import dev.jason.gboardpatches.patches.gboard.shared.applyVoidExitLifecycleDelegate
import dev.jason.gboardpatches.patches.gboard.shared.findMutableMethodOrThrow
import dev.jason.gboardpatches.patches.gboard.shared.gboardPatchesExtensionCarrierPatch
import dev.jason.gboardpatches.patches.gboard.shared.runtimeabi.RuntimeCallId
import dev.jason.gboardpatches.patches.shared.Constants.COMPATIBILITY_GBOARD

/**
 * Injects thin lifecycle delegates so the extension can hide Gboard's IME collapse
 * chevron (or the full NavigationBarFrame) without touching InputView padding or
 * mid-layout Window.setLayout loops.
 */
internal val gboardHideCollapseChevronLifecyclePatch = bytecodePatch(
    description = "在 Gboard IME Window lifecycle 加入 Hide Collapse Chevron runtime delegate。",
) {
    compatibleWith(COMPATIBILITY_GBOARD)
    dependsOn(gboardPatchesExtensionCarrierPatch)

    execute {
        findMutableMethodOrThrow(GboardHideCollapseChevronTargets.onWindowShown)
            .applyEntryLifecycleDelegate(
                RuntimeCallId.HIDE_COLLAPSE_CHEVRON_RUNTIME_ON_WINDOW_SHOWN,
                "p0 .. p0",
            )
        findMutableMethodOrThrow(GboardHideCollapseChevronTargets.onStartInputView)
            .applyVoidExitLifecycleDelegate(
                RuntimeCallId.HIDE_COLLAPSE_CHEVRON_RUNTIME_ON_INPUT_VIEW_STARTED,
                "p0 .. p0",
            )
    }
}
