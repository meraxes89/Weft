package dev.weft.telemetry

import dev.weft.WeftAtomicInt
import dev.weft.WeftAtomicLong

/**
 * Immutable snapshot of Weft frame/park/backdrop counters across all KMP targets.
 */
public data class WeftTelemetrySnapshot(
    val activeWakeLeases: Int,
    val totalFramesDrawn: Long,
    val idleParkedWindows: Long,
    val backdropReRecords: Long,
    val backdropSkippedByGate: Long,
    val shaderWarmupsCompleted: Long,
)

/**
 * Zero-allocation process-wide telemetry counters for CI idle-park and backdrop gates.
 * All hot-path increments operate on atomic primitives without locking or allocating.
 */
public object WeftTelemetry {
    private val activeWakeLeases = WeftAtomicInt(0)
    private val totalFramesDrawn = WeftAtomicLong(0L)
    private val idleParkedWindows = WeftAtomicLong(0L)
    private val backdropReRecords = WeftAtomicLong(0L)
    private val backdropSkippedByGate = WeftAtomicLong(0L)
    private val shaderWarmupsCompleted = WeftAtomicLong(0L)

    public fun recordWakeLeaseDelta(delta: Int) {
        activeWakeLeases.addAndGet(delta)
    }

    public fun recordFrameDrawn() {
        totalFramesDrawn.incrementAndGet()
    }

    public fun recordIdlePark() {
        idleParkedWindows.incrementAndGet()
    }

    public fun recordBackdropRecorded() {
        backdropReRecords.incrementAndGet()
    }

    public fun recordBackdropSkipped() {
        backdropSkippedByGate.incrementAndGet()
    }

    public fun recordShaderWarmup() {
        shaderWarmupsCompleted.incrementAndGet()
    }

    public fun snapshot(): WeftTelemetrySnapshot =
        WeftTelemetrySnapshot(
            activeWakeLeases = activeWakeLeases.get(),
            totalFramesDrawn = totalFramesDrawn.get(),
            idleParkedWindows = idleParkedWindows.get(),
            backdropReRecords = backdropReRecords.get(),
            backdropSkippedByGate = backdropSkippedByGate.get(),
            shaderWarmupsCompleted = shaderWarmupsCompleted.get(),
        )

    public fun reset() {
        activeWakeLeases.set(0)
        totalFramesDrawn.set(0L)
        idleParkedWindows.set(0L)
        backdropReRecords.set(0L)
        backdropSkippedByGate.set(0L)
        shaderWarmupsCompleted.set(0L)
    }
}
