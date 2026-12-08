package dev.weft.compose

import androidx.compose.runtime.snapshots.Snapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WeftSnapshotGuardTest {

    @Test
    fun readingPhaseInsideCompositionSnapshotThrowsWhenStrict() {
        val source = WeftAnimatedPhaseSource(
            tag = "test_phase",
            durationMs = 1000,
            reverse = true,
            initialPhase = 0f,
        )
        source.setActiveState(true)
        WeftSnapshotGuard.strictDebugChecks = true

        val snapshot = Snapshot.takeSnapshot(readObserver = { _ -> })
        var threw = false
        try {
            snapshot.enter {
                source.sampleFloat(500_000_000L)
            }
        } catch (e: IllegalStateException) {
            threw = true
            assertTrue(e.message!!.contains("Weft invariant violation"))
        } finally {
            snapshot.dispose()
        }
        assertTrue("Expected WeftSnapshotGuard to reject composition snapshot read", threw)
    }

    @Test
    fun phaseCyclesDeterministicallyInDrawPhaseAndParksWhenInactive() {
        WeftSnapshotGuard.strictDebugChecks = true
        val source = WeftAnimatedPhaseSource(
            tag = "draw_phase",
            durationMs = 1000,
            reverse = true,
            initialPhase = 0f,
        )

        source.setActiveState(true)
        assertEquals(0f, source.sampleFloat(1_000_000_000L), 0.0001f)
        assertEquals(0.5f, source.sampleFloat(1_500_000_000L), 0.0001f)
        assertEquals(0.25f, source.sampleFloat(2_750_000_000L), 0.0001f)

        source.setActiveState(false)
        assertFalse(source.isActive)
        // When parked, sampling returns last frozen phase without advancing.
        assertEquals(0.25f, source.sampleFloat(5_000_000_000L), 0.0001f)
    }
}
