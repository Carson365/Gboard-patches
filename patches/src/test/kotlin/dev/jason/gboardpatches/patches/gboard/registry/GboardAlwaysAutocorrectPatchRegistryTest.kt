package dev.jason.gboardpatches.patches.gboard.registry

import dev.jason.gboardpatches.patches.gboard.shared.generated.GboardTargetAdmission
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GboardAlwaysAutocorrectPatchRegistryTest {
    @Test
    fun alwaysAutocorrectIsAnIndependentDefaultEnabledPublicPatch() {
        assertEquals("Always Autocorrect", gboardAlwaysAutocorrectPatch.name)
        assertTrue(gboardAlwaysAutocorrectPatch.default)
        assertTrue(
            gboardAlwaysAutocorrectPatch.description.orEmpty().contains(
                "Force autocorrect and suggestions regardless of app or field opt-out flags",
            ),
        )
        assertEquals(
            setOf("always_autocorrect.policy"),
            GboardTargetAdmission.admittedContributionIdsByFeature["always_autocorrect"],
        )
    }
}
