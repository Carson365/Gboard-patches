package dev.jason.gboardpatches.patches.gboard.features.hidecollapsechevron

import app.morphe.patcher.patch.resourcePatch
import dev.jason.gboardpatches.patches.gboard.features.featureflags.applyFeatureMarker
import dev.jason.gboardpatches.patches.shared.Constants.COMPATIBILITY_GBOARD

internal const val HIDE_COLLAPSE_CHEVRON_FEATURE_MARKER =
    "dev.jason.gboardpatches.feature.hide_collapse_chevron"

internal val gboardHideCollapseChevronFeatureMarkerPatch = resourcePatch(
    description = "標記 Hide Collapse Chevron feature 已被打入 target APK。",
) {
    compatibleWith(COMPATIBILITY_GBOARD)
    finalize { applyFeatureMarker(HIDE_COLLAPSE_CHEVRON_FEATURE_MARKER) }
}
