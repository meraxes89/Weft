package dev.weft.boot

import dev.weft.WeftConfig
import kotlin.concurrent.Volatile

/**
 * Coarse cold-start lifecycle stage so Weft never burns Frame 0 budget on
 * native `dlopen`, shader compilation, or offscreen FBO allocation.
 */
public enum class WeftBootStage {
    /** Before Frame 1 / `reportFullyDrawn()`: 0 native dlopen, 0 AGSL compile, 0 FBO allocs. */
    Frame0,

    /** First Home frame rendered; UI interactive. Background thread loads native libs & warms codecs. */
    PostFrame1,

    /** Idle / >= 150 ms after Frame 1: run 1x1 shader pre-warm & promote 0.25x WeftBackdrop. */
    Warmed,
}

/**
 * Lock-free cold-start stage gate (zero Compose Snapshot reads).
 */
public object WeftBootGate {
    @Volatile
    private var stageOrdinal: Int = if (WeftConfig.deferBootInit) 0 else 2

    private val postFrame1Listeners = mutableListOf<() -> Unit>()
    private val warmedListeners = mutableListOf<() -> Unit>()

    public val currentStage: WeftBootStage
        get() = WeftBootStage.entries[stageOrdinal]

    public val isWarmed: Boolean
        get() = if (!WeftConfig.deferBootInit) true else stageOrdinal >= WeftBootStage.Warmed.ordinal

    /**
     * Registers [listener] to run once [WeftBootStage.PostFrame1] is reached
     * (or immediately if already reached).
     */
    public fun onPostFrame1(listener: () -> Unit) {
        if (stageOrdinal >= WeftBootStage.PostFrame1.ordinal || !WeftConfig.deferBootInit) {
            listener()
            return
        }
        postFrame1Listeners.add(listener)
    }

    /**
     * Registers [listener] to run once [WeftBootStage.Warmed] is reached
     * (or immediately if already reached).
     */
    public fun onWarmed(listener: () -> Unit) {
        if (isWarmed) {
            listener()
            return
        }
        warmedListeners.add(listener)
    }

    /**
     * Advances from [WeftBootStage.Frame0] to [WeftBootStage.PostFrame1], invoking
     * registered listeners and [onPostFrame1].
     */
    public fun markFirstFrameDrawn(onPostFrame1: (() -> Unit)? = null) {
        if (stageOrdinal < WeftBootStage.PostFrame1.ordinal) {
            stageOrdinal = WeftBootStage.PostFrame1.ordinal
            for (i in postFrame1Listeners.indices) {
                postFrame1Listeners[i].invoke()
            }
            postFrame1Listeners.clear()
        }
        onPostFrame1?.invoke()
    }

    /**
     * Advances to [WeftBootStage.Warmed], invoking registered listeners and [onWarmed].
     */
    public fun markWarmed(onWarmed: (() -> Unit)? = null) {
        if (stageOrdinal < WeftBootStage.PostFrame1.ordinal) {
            markFirstFrameDrawn()
        }
        if (stageOrdinal < WeftBootStage.Warmed.ordinal) {
            stageOrdinal = WeftBootStage.Warmed.ordinal
            for (i in warmedListeners.indices) {
                warmedListeners[i].invoke()
            }
            warmedListeners.clear()
        }
        onWarmed?.invoke()
    }

    /**
     * Resets stage to [WeftBootStage.Frame0] when [WeftConfig.deferBootInit] is true.
     * Intended for unit tests.
     */
    public fun resetForTest() {
        postFrame1Listeners.clear()
        warmedListeners.clear()
        stageOrdinal = if (WeftConfig.deferBootInit) 0 else 2
    }
}
