package dev.jason.gboardpatches.patches.gboard.registry

import dev.jason.gboardpatches.patches.gboard.shared.generated.GboardTargetAdmission
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GboardHideCollapseChevronPatchRegistryTest {
    @Test
    fun hideCollapseChevronIsAnIndependentDefaultEnabledPublicPatch() {
        assertEquals("Hide Collapse Chevron", gboardHideCollapseChevronPatch.name)
        assertTrue(gboardHideCollapseChevronPatch.default)
        assertTrue(
            gboardHideCollapseChevronPatch.description.orEmpty().contains(
                "Hide Gboard's IME collapse chevron",
            ),
        )
        assertEquals(
            setOf("hide_collapse_chevron.lifecycle"),
            GboardTargetAdmission.admittedContributionIdsByFeature["hide_collapse_chevron"],
        )
    }
}
