package dev.jason.gboardpatches.patches.gboard.features.hidecollapsechevron

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

class GboardHideCollapseChevronPatchShapeTest {
    @Test
    fun lifecyclePatchHooksWindowShownAndInputViewWithoutPaddingOrSetLayoutLoops() {
        val source = Files.readString(LIFECYCLE_PATCH, StandardCharsets.UTF_8)
        assertTrue(source.contains("HIDE_COLLAPSE_CHEVRON_RUNTIME_ON_WINDOW_SHOWN"))
        assertTrue(source.contains("HIDE_COLLAPSE_CHEVRON_RUNTIME_ON_INPUT_VIEW_STARTED"))
        assertTrue(source.contains("applyEntryLifecycleDelegate"))
        assertTrue(source.contains("applyVoidExitLifecycleDelegate"))
        assertFalse(source.contains("setLayout("))
        assertFalse(source.contains("setPadding("))
        assertFalse(source.contains("installInputViewPaddingFilter"))
        assertFalse(source.contains("installComputeInsetsClamp"))
        assertFalse(source.contains("onComputeInsets"))
    }

    @Test
    fun runtimeAvoidsRemoveViewAndPaddingRewrites() {
        val source = Files.readString(RUNTIME, StandardCharsets.UTF_8)
        assertTrue(source.contains("NavigationBarFrame"))
        assertTrue(source.contains("View.GONE"))
        assertFalse(source.contains("removeView("))
        assertFalse(source.contains("setPadding("))
        assertFalse(source.contains("FLAG_LAYOUT_NO_LIMITS"))
        assertFalse(source.contains("setLayout("))
    }

    private companion object {
        val LIFECYCLE_PATCH = Path.of(
            "src/main/kotlin/dev/jason/gboardpatches/patches/gboard/features/" +
                "hidecollapsechevron/GboardHideCollapseChevronLifecyclePatch.kt",
        )
        val RUNTIME = Path.of(
            "../extensions/extension/src/main/java/dev/jason/gboardpatches/extension/" +
                "hidecollapsechevron/GboardHideCollapseChevronRuntime.java",
        )
    }
}
