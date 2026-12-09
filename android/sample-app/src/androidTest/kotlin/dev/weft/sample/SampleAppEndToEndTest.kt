package dev.weft.sample

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SampleAppEndToEndTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    @Test
    fun mainActivityRunsNativeC11TriadLoopAndSwitchesModes() {
        composeRule.mainClock.autoAdvance = false
        composeRule.mainClock.advanceTimeByFrame()

        // The sample drives WeftBootGate to PostFrame1 after its first frame
        // (ADR-0005) and only then constructs its Steward, so under the manual
        // clock the backend label flips to C11 Native a few frames in.
        val bootDeadline = System.currentTimeMillis() + 10_000L
        while (System.currentTimeMillis() < bootDeadline) {
            composeRule.mainClock.advanceTimeByFrame()
            val text = try {
                composeRule.onNodeWithTag("backend_label").fetchSemanticsNode()
                    .config.getOrElse(SemanticsProperties.Text) { emptyList() }
                    .joinToString("") { it.text }
            } catch (_: AssertionError) {
                ""
            }
            if (text.contains("C11 Native (libweft_core.so)")) break
        }

        composeRule.onNodeWithTag("backend_label")
            .assertIsDisplayed()
            .assertTextContains("C11 Native (libweft_core.so)", substring = true)

        composeRule.onNodeWithTag("weft_canvas").assertIsDisplayed()

        // Step frames manually while the vsync-paced producer + draw-phase claim loop run.
        var pub = 0L
        var claim = 0L
        val deadline = System.currentTimeMillis() + 10_000L
        while (System.currentTimeMillis() < deadline && (pub <= 5L || claim <= 0L)) {
            composeRule.mainClock.advanceTimeBy(16L)
            Thread.sleep(20)
            val node = composeRule.onNodeWithTag("telemetry_label").fetchSemanticsNode()
            val text = node.config.getOrElse(SemanticsProperties.Text) { emptyList() }
                .joinToString("") { it.text }
            pub = Regex("pub=(\\d+)").find(text)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
            claim = Regex("claim=(\\d+)").find(text)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        }
        assertTrue("Expected pub > 5 and claim > 0, got pub=$pub claim=$claim", pub > 5L && claim > 0L)

        // Switch visual modes while the C11 channel continues streaming.
        composeRule.onNodeWithTag("mode_pulse").performClick()
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.onNodeWithTag("mode_wave").performClick()
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.onNodeWithTag("mode_orbit").performClick()
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.onNodeWithTag("weft_canvas").assertIsDisplayed()
    }
}
