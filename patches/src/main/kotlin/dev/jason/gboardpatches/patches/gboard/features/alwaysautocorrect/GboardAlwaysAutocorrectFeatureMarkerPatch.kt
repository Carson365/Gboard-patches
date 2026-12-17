package dev.jason.gboardpatches.patches.gboard.features.alwaysautocorrect

import app.morphe.patcher.patch.resourcePatch
import dev.jason.gboardpatches.patches.gboard.features.featureflags.applyFeatureMarker
import dev.jason.gboardpatches.patches.shared.Constants.COMPATIBILITY_GBOARD

internal const val ALWAYS_AUTOCORRECT_FEATURE_MARKER =
    "dev.jason.gboardpatches.feature.always_autocorrect"

internal val gboardAlwaysAutocorrectFeatureMarkerPatch = resourcePatch(
    description = "標記 Always Autocorrect feature 已被打入 target APK。",
) {
    compatibleWith(COMPATIBILITY_GBOARD)
    finalize { applyFeatureMarker(ALWAYS_AUTOCORRECT_FEATURE_MARKER) }
}
