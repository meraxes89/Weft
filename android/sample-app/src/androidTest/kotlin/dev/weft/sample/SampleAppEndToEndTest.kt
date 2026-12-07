package dev.weft.sample

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SampleAppEndToEndTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    @Test
    fun mainActivityRunsNativeC11TriadLoopAndSwitchesModes() {
        composeRule.onNodeWithTag("backend_label")
            .assertIsDisplayed()
            .assertTextContains("C11 Native (libweft_core.so)", substring = true)

        composeRule.onNodeWithTag("weft_canvas").assertIsDisplayed()

        // Wait for the vsync-paced producer + draw-phase claim loop to advance.
        composeRule.waitUntil(timeoutMillis = 5_000) {
            val node = composeRule.onNodeWithTag("telemetry_label").fetchSemanticsNode()
            val text = node.config.getOrElse(androidx.compose.ui.semantics.SemanticsProperties.Text) { emptyList() }
                .joinToString("") { it.text }
            val pub = Regex("pub=(\\d+)").find(text)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
            val claim = Regex("claim=(\\d+)").find(text)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
            pub > 5L && claim > 0L
        }

        // Switch visual modes while the C11 channel continues streaming.
        composeRule.onNodeWithTag("mode_pulse").performClick()
        composeRule.onNodeWithTag("mode_wave").performClick()
        composeRule.onNodeWithTag("mode_orbit").performClick()
        composeRule.onNodeWithTag("weft_canvas").assertIsDisplayed()
    }
}
