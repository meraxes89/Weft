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

    /** Keep NowPlaying warm post-boot with parked collectors instead of cold-mounting on expand settle. */
    @Volatile
    public var enableWarmSheetSlot: Boolean = true

    /** Use single-node WeftDirectCardNode with pre-measured TextLayoutResult for shelf cards. */
    @Volatile
    public var enableDirectCardNode: Boolean = true

    /** Enable WeftWakeAuthority.activeLeaseSnapshot() diagnostics for paused idle leak detection. */
    @Volatile
    public var enableLeaseTripwire: Boolean = true
}
