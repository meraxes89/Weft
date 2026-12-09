package dev.weft.boot

import dev.weft.WeftConfig
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WeftBootGateTest {
    @AfterTest
    fun tearDown() {
        WeftConfig.deferBootInit = true
        WeftBootGate.resetForTest()
    }

    @Test
    fun transitionsMonotonicallyFromFrame0ToWarmed() {
        WeftConfig.deferBootInit = true
        WeftBootGate.resetForTest()

        assertEquals(WeftBootStage.Frame0, WeftBootGate.currentStage)
        assertFalse(WeftBootGate.isWarmed)

        var postFrame1Count = 0
        var warmedCount = 0
        WeftBootGate.onPostFrame1 { postFrame1Count++ }
        WeftBootGate.onWarmed { warmedCount++ }

        assertEquals(0, postFrame1Count)
        assertEquals(0, warmedCount)

        WeftBootGate.markFirstFrameDrawn()
        assertEquals(WeftBootStage.PostFrame1, WeftBootGate.currentStage)
        assertEquals(1, postFrame1Count)
        assertEquals(0, warmedCount)

        WeftBootGate.markWarmed()
        assertEquals(WeftBootStage.Warmed, WeftBootGate.currentStage)
        assertTrue(WeftBootGate.isWarmed)
        assertEquals(1, postFrame1Count)
        assertEquals(1, warmedCount)
    }

    @Test
    fun killSwitchBypassesFrame0Gate() {
        WeftConfig.deferBootInit = false
        WeftBootGate.resetForTest()

        assertEquals(WeftBootStage.Warmed, WeftBootGate.currentStage)
        assertTrue(WeftBootGate.isWarmed)

        var invoked = false
        WeftBootGate.onWarmed { invoked = true }
        assertTrue(invoked)
    }
}
