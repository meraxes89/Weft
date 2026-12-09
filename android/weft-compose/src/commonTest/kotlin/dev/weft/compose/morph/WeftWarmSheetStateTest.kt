package dev.weft.compose.morph

import dev.weft.boot.WeftBootStage
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WeftWarmSheetStateTest {
    @Test
    fun remainsUnmountedAtFrame0UntilWarmedOrExpanded() {
        val state = WeftWarmSheetState()
        assertFalse(state.shouldMount(isExpandedOrDragging = false, bootStage = WeftBootStage.Frame0))
        assertFalse(state.shouldMount(isExpandedOrDragging = false, bootStage = WeftBootStage.PostFrame1))

        assertTrue(state.shouldMount(isExpandedOrDragging = false, bootStage = WeftBootStage.Warmed))
        // Once mounted post-boot, stays warm even if bootStage arg varies
        assertTrue(state.shouldMount(isExpandedOrDragging = false, bootStage = WeftBootStage.PostFrame1))
    }

    @Test
    fun mountsImmediatelyIfUserExpandsBeforeWarmed() {
        val state = WeftWarmSheetState()
        assertTrue(state.shouldMount(isExpandedOrDragging = true, bootStage = WeftBootStage.Frame0))
    }
}
