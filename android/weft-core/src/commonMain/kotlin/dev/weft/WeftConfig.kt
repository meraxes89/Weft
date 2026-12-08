package dev.weft

import kotlin.concurrent.Volatile

/**
 * Runtime kill switches for Weft v0.5.0 pipeline boundaries.
 *
 * All flags default to `true`. Toggling any flag to `false` restores the
 * pre-v0.5.0 behavior for that boundary without rebuilding Weft, enabling
 * single-APK bisection on target devices.
 */
public object WeftConfig {
    /** Defer native JNI load, shader warmup, and backdrop FBO allocation past Frame 1. */
    @Volatile
    public var deferBootInit: Boolean = true

    /** Use WeftSheetMorphHost 5-state proxy to keep heavy expanded sheets unmounted during morphs. */
    @Volatile
    public var enableSheetMorphProxy: Boolean = true

    /** Split playback rendering into 0.25x 24-30 Hz ambient, 0 Hz cached chrome, and 120 Hz motion planes. */
    @Volatile
    public var multiRatePlaybackPlanes: Boolean = true

    /** Enable draw-phase scroll velocity tracking, scroll-shed LOD, and fling-gated texture uploads. */
    @Volatile
    public var enableScrollPipeline: Boolean = true
}
