# Architecture Specification: `WeftPlayheadChannel` & `Modifier.weftCanvasScope`

| Field | Value |
| :--- | :--- |
| **Status** | Proposed Architecture & Implementation Spec (Workstream 4) |
| **Target Modules** | `dev.weft:weft-core` (`WeftPlayheadChannel`, `WeftPlayheadLayout`, `WeftPlayheadExtrapolator`), `dev.weft:weft-compose` (`BaseWeftDrawNode`, `Modifier.weftCanvasScope`, `Modifier.weftPlayheadCanvas`) |
| **Companion Specs** | `RFC-weft-layer.md` (Workstream 1), `RFC-weft-shader-texture-bridge.md` (Workstream 2), `RFC-weft-text-sweep-threshold.md` (Workstream 3) |
| **First Production Consumer** | Streamify (`SweepPlayhead`, `SoundCloudWaveform`, `WavySeekBar`, `ProgressRail`, `MiniPlayerWavyProgressRing`, `NowPlayingScreen`, `LyricsView`) |
| **Hardware Baseline** | Vivo V2336 (Snapdragon 4 Gen 2, Adreno 613, Android 16 / API 36, 120 Hz) |
| **Primary Invariants** | $20\text{ Hz} \rightarrow 120\text{ Hz}$ zero-lag extrapolation, $0$ Compose coroutines / `SnapshotState` writes, $0\text{ B/frame}$ hot-path allocation (zero `Long`/`Boolean` boxing), $0\%$ paused GPU/draw work |

---

## 1. Executive Verdict & Five Critical Architectural Catches

Bridging ~20 Hz media-player position ticks (ExoPlayer / Media3 / desktop audio backends) into 120 Hz Compose `DrawScope` graphics exposes **five subtle mathematical and JVM/ART traps** that silently break naive extrapolators and zero-alloc guarantees:

1. **Catch #1 — First-Order Low-Pass Catch-Up Introduces Permanent Steady-State Lag:**
   A naive exponential filter $x_{k} = x_{k-1} + (T_k - x_{k-1})\,(1 - e^{-\Delta t / \tau})$ tracking a ramp $T(t) = v \cdot t$ exhibits a permanent steady-state tracking error of $\tau \cdot v$. For Streamify's `STEADY_DRIFT_MS = 3000.0` waveform config, a pure target-tracking filter lags **3.0 full seconds** behind the audio!
   - **Solution — Velocity-Feedforward Phase-Locked Loop (PLL):** Predict forward along playback velocity first ($p_k = x_{k-1} + \Delta t \cdot v$), then exponentially bleed only the *residual phase error* $(T_k - p_k)$ over `catchUpMs`:
     $$x_k = p_k + (T_k - p_k)\left(1 - e^{-\Delta t / \tau}\right)$$
     Result: **$0.0\text{ ms}$ steady-state lag** at any playback speed ($0.5\times\text{--}2.0\times$) and any `catchUpMs` ($150\text{ ms}$ or $3000\text{ ms}$), frame-rate independent across 60 / 90 / 120 / 144 Hz, while still smoothing 20 Hz jitter without backward stepping.

2. **Catch #2 — Kotlin `Function4<..., Long, Boolean>` Autoboxes 24–48 B Every VSYNC:**
   Standard Kotlin lambda types `(FloatBuffer, IntBuffer, Long) -> Unit` and `DrawScope.(Long, Long, Boolean) -> Unit` compile to `Function4<..., java.lang.Long, ...>`. Because nanosecond timestamps and song positions exceed the JVM `LongCache` range $[-128, 127]$, every 120 Hz VSYNC allocates **24–48 bytes** on the heap.
   - **Solution — Unboxed Kotlin `fun interface` (SAM) Drawers:** Declaring `fun interface WeftCanvasScopeDrawer` and `fun interface WeftPlayheadDrawer` compiles to primitive JVM descriptors `(DrawScope, FloatBuffer, IntBuffer, long)` and `(DrawScope, long, long, boolean)`. Callers keep identical trailing-lambda ergonomics with **strictly $0\text{ B/frame}$ boxing**.

3. **Catch #3 — `durationMs == C.TIME_UNSET` ($< 0$) & Mid-VSYNC Producer Clock Skew:**
   During Media3 buffering, track switches, or live radio streams, `durationMs` is `-9223372036854775807L` (`C.TIME_UNSET`) or `0L`, causing `coerceIn(0.0, durationMs.toDouble())` to throw `IllegalArgumentException`. Furthermore, if a producer publishes mid-frame slightly after `Choreographer.frameTimeNanos` was latched, `frameTimeNanos - prodTsNs` is negative.
   - **Solution:** Treat `durationMs <= 0L` as unbounded (`max(0.0, raw)` with `progress = 0f`), clamp `elapsedNs = max(0L, frameTimeNanos - prodTsNs)`, and sanitize non-finite/negative `speed`.

4. **Catch #4 — Buffering Stall Redraw Spin After `maxExtrapolationMs`:**
   If a network stall freezes the 20 Hz producer while `isPlaying == true`, the extrapolator caps at `reportedMs + maxExtrapolationMs * speed`. Naively checking `if (isPlaying) invalidateDraw()` keeps redrawing the exact same capped progress bar at 120 Hz for the entire duration of the stall.
   - **Solution — Automatic Stall Quiescence:** `WeftPlayheadExtrapolator.step()` returns `Boolean` (`didPositionAdvance`). Once `elapsedMs >= maxExtrapolationMs` and `|nextMs - prevMs| < 1e-3`, `step()` returns `false` and suppresses `invalidateDraw()` until the next real slot arrives from the producer (**0% GPU waste during stalls**).

5. **Catch #5 — Duplicating `Choreographer` & Hazard-Pin Lifecycle Across Draw Nodes:**
   Copying `WeftCanvasNode`'s `Choreographer`, `FreshnessRing`, `releaseSlot`, `reader` swap, and `AutoPark` code into `WeftCanvasScopeNode` and `WeftPlayheadCanvasNode` invites subtle slot-leak divergence.
   - **Solution — Single Shared `BaseWeftDrawNode`:** Extract all slot/Choreographer/idle/freshness machinery into one internal abstract `BaseWeftDrawNode : Modifier.Node(), DrawModifierNode, Choreographer.FrameCallback, WeftClaimSource`. `WeftCanvasNode`, `WeftCanvasScopeNode`, and `WeftPlayheadCanvasNode` become thin ~40-line specializations.

---

## 2. `WeftPlayheadChannel` Architecture (`dev.weft:weft-core`)

Placing `WeftPlayheadChannel`, `WeftPlayheadLayout`, and `WeftPlayheadExtrapolator` in `weft-core` (zero Android/Compose dependency) lets ExoPlayer/Media3 services, desktop audio backends, and Rust DSP threads publish directly into the channel while UI consumers across `weftCanvasScope`, `weftLayer`, `weftShader`, and `weftTextSweep` share the exact same 8-slot hazard-pin fanout.

### 2.1 Binary Slot Payload Contract (32 Bytes, 8-Byte Aligned)

Every slot holds a fixed **32-byte** little-endian struct (`WEFT_PLAYHEAD_SLOT_BYTES = 32`), fitting inside half of a single 64 B ARM64 cache line with natural 8-byte alignment for `Long` reads:

| Byte Offset | Size | Type | Field | Semantics |
| :---: | :---: | :--- | :--- | :--- |
| `0` | 8 B | `Long` | `positionMs` | Reported media position in ms ($\ge 0$; never overflows) |
| `8` | 8 B | `Long` | `durationMs` | Total track duration in ms ($\le 0$ = unknown / live stream) |
| `16` | 4 B | `Float` | `speed` | Playback speed multiplier (e.g. `1.0f`, `1.25f`, `0.5f`) |
| `20` | 4 B | `Int` | `flags` | Bit 0: `FLAG_PLAYING` (`1 shl 0`); Bit 1: `FLAG_DISCONTINUITY` (`1 shl 1`); Bit 2: `FLAG_BUFFERING` (`1 shl 2`) |
| `24` | 4 B | `Int` | `seekEpoch` | Monotonic discontinuity counter — incremented on every seek, track skip, or loop wrap |
| `28` | 4 B | `Int` | `reserved` | Schema version / padding (`0` in v1) |
| *Slot Header* | 8 B | `Long` | `prodTsNs` | Already stored in `weft_slot_t.prod_ts_ns` (`CLOCK_MONOTONIC` / `System.nanoTime()`), read via `@CriticalNative reader.slotProdTimestampNs(slot)` |

```kotlin
package dev.weft.playhead

import dev.weft.WeftSlotChannel
import dev.weft.WeftSlotReader
import dev.weft.WeftWakeable
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicInteger

public object WeftPlayheadLayout {
    public const val SLOT_BYTES: Int = 32

    public const val OFF_POSITION_MS: Int = 0
    public const val OFF_DURATION_MS: Int = 8
    public const val OFF_SPEED: Int = 16
    public const val OFF_FLAGS: Int = 20
    public const val OFF_SEEK_EPOCH: Int = 24
    public const val OFF_RESERVED: Int = 28

    public const val FLAG_PLAYING: Int = 1 shl 0
    public const val FLAG_DISCONTINUITY: Int = 1 shl 1
    public const val FLAG_BUFFERING: Int = 1 shl 2

    public fun readPositionMs(buf: ByteBuffer): Long = buf.getLong(OFF_POSITION_MS)
    public fun readDurationMs(buf: ByteBuffer): Long = buf.getLong(OFF_DURATION_MS)
    public fun readSpeed(buf: ByteBuffer): Float = buf.getFloat(OFF_SPEED)
    public fun readFlags(buf: ByteBuffer): Int = buf.getInt(OFF_FLAGS)
    public fun readSeekEpoch(buf: ByteBuffer): Int = buf.getInt(OFF_SEEK_EPOCH)
    public fun isPlaying(flags: Int): Boolean = (flags and FLAG_PLAYING) != 0
}

/**
 * Lock-free, zero-allocation media playhead channel built over an 8-slot hazard-pin
 * [WeftSlotChannel] (supports up to 6 independent readers or 1 UI WeftFrameHub).
 *
 * Thread safety: Single producer calls [publish] / [publishSeek]; multiple consumers
 * claim slots lock-free via [createReader].
 */
public class WeftPlayheadChannel(
    maxReaders: Int = 4,
) : AutoCloseable, WeftWakeable {

    private val channel: WeftSlotChannel = WeftSlotChannel(
        slotBytes = WeftPlayheadLayout.SLOT_BYTES,
        maxReaders = maxReaders,
    )
    private val seekEpochCounter = AtomicInteger(0)

    // Pre-allocated optional UI wake bridge for AutoPark idle policy (0 B steady state)
    private val wakeState = AtomicInteger(WAKE_ARMED)
    @Volatile private var wakeCallback: Runnable? = null

    public fun createReader(): WeftSlotReader = channel.createReader()

    /**
     * Publishes a regular periodic (~20 Hz) playhead tick directly into the next C11 slot.
     *
     * @param prodTsNs Monotonic timestamp (`System.nanoTime()` or `AudioTimestamp.nanoTime`)
     *                 when [positionMs] was sampled.
     */
    public fun publish(
        positionMs: Long,
        durationMs: Long,
        speed: Float = 1.0f,
        isPlaying: Boolean,
        isBuffering: Boolean = false,
        discontinuity: Boolean = false,
        prodTsNs: Long = System.nanoTime(),
    ) {
        val epoch = if (discontinuity) seekEpochCounter.incrementAndGet() else seekEpochCounter.get()
        var flags = 0
        if (isPlaying) flags = flags or WeftPlayheadLayout.FLAG_PLAYING
        if (discontinuity) flags = flags or WeftPlayheadLayout.FLAG_DISCONTINUITY
        if (isBuffering) flags = flags or WeftPlayheadLayout.FLAG_BUFFERING

        val safeSpeed = if (speed.isFinite() && speed > 0f) speed else 1.0f

        channel.writeInPlace(prodTsNs) { buf ->
            buf.putLong(WeftPlayheadLayout.OFF_POSITION_MS, positionMs.coerceAtLeast(0L))
            buf.putLong(WeftPlayheadLayout.OFF_DURATION_MS, durationMs)
            buf.putFloat(WeftPlayheadLayout.OFF_SPEED, safeSpeed)
            buf.putInt(WeftPlayheadLayout.OFF_FLAGS, flags)
            buf.putInt(WeftPlayheadLayout.OFF_SEEK_EPOCH, epoch)
            buf.putInt(WeftPlayheadLayout.OFF_RESERVED, 0)
        }

        // Fast-path when UI is active: 1 relaxed atomic load (~2 ns), 0 B allocated
        if (wakeState.get() == WAKE_PARKED && wakeState.compareAndSet(WAKE_PARKED, WAKE_ARMED)) {
            wakeCallback?.run()
        }
    }

    /** Convenience for explicit user seeks, track transitions, or loop wraps (always bumps seekEpoch). */
    public fun publishSeek(
        positionMs: Long,
        durationMs: Long,
        speed: Float = 1.0f,
        isPlaying: Boolean,
        prodTsNs: Long = System.nanoTime(),
    ) = publish(
        positionMs = positionMs,
        durationMs = durationMs,
        speed = speed,
        isPlaying = isPlaying,
        discontinuity = true,
        prodTsNs = prodTsNs,
    )

    override fun armWakeCallback(callback: Runnable) {
        wakeCallback = callback
        wakeState.set(WAKE_PARKED)
    }

    override fun disarmWakeCallback(callback: Runnable) {
        if (wakeCallback === callback) {
            wakeState.set(WAKE_ARMED)
            wakeCallback = null
        }
    }

    override fun close() {
        wakeCallback = null
        channel.close()
    }

    private companion object {
        const val WAKE_ARMED = 0
        const val WAKE_PARKED = 1
    }
}
```

### 2.2 Extrapolation & Jitter-Smoothing Math (`WeftPlayheadConfig` & `WeftPlayheadExtrapolator`)

```kotlin
package dev.weft.playhead

import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min

/**
 * Configures client-side 20 Hz -> 120 Hz playhead extrapolation and jitter smoothing.
 * Includes drop-in presets matching Streamify's Direct, SweepPlayhead, and SteadyPlayhead policies.
 */
public data class WeftPlayheadConfig(
    /** Maximum wall-clock ms to extrapolate beyond the last producer tick before freezing on stall. */
    public val maxExtrapolationMs: Double = 250.0,
    /** Exponential phase-error catch-up time constant in ms (0.0 = direct exact tracking, no smoothing). */
    public val catchUpMs: Double = 150.0,
    /** Phase error threshold (ms) above which playhead snaps immediately (seeks / severe stalls). */
    public val snapThresholdMs: Double = 500.0,
    /** If true, never step backwards during continuous playback unless seekEpoch or snapThreshold fires. */
    public val monotonicWhilePlaying: Boolean = true,
) {
    init {
        require(maxExtrapolationMs >= 0.0) { "maxExtrapolationMs must be >= 0" }
        require(catchUpMs >= 0.0) { "catchUpMs must be >= 0" }
        require(snapThresholdMs >= 0.0) { "snapThresholdMs must be >= 0" }
    }

    public companion object {
        /** Exact, unsmoothed dead-reckoning for progress rails and numeric timers. */
        public val Direct: WeftPlayheadConfig = WeftPlayheadConfig(
            maxExtrapolationMs = 250.0,
            catchUpMs = 0.0,
            snapThresholdMs = 0.0,
            monotonicWhilePlaying = false,
        )

        /** Matches Streamify's SweepPlayhead (lyrics, seekbars): tight monotonic catch-up. */
        public val Sweep: WeftPlayheadConfig = WeftPlayheadConfig(
            maxExtrapolationMs = 250.0,
            catchUpMs = 150.0,
            snapThresholdMs = 500.0,
            monotonicWhilePlaying = true,
        )

        /** Matches Streamify's SteadyPlayhead (SoundCloudWaveform): ultra-smooth zero-lag scroll. */
        public val Steady: WeftPlayheadConfig = WeftPlayheadConfig(
            maxExtrapolationMs = 1000.0,
            catchUpMs = 3000.0,
            snapThresholdMs = 2000.0,
            monotonicWhilePlaying = true,
        )
    }
}

/**
 * Reusable, zero-allocation playhead state holder & velocity-feedforward PLL extrapolator.
 * Lives exclusively on the consumer (UI) thread inside a node or WeftFrameHub.
 */
public class WeftPlayheadExtrapolator(
    public var config: WeftPlayheadConfig = WeftPlayheadConfig.Sweep,
) {
    // Last reported slot state
    private var hasSample: Boolean = false
    private var reportedMs: Long = 0L
    private var reportedProdTsNs: Long = 0L
    private var lastSeekEpoch: Int = Int.MIN_VALUE

    // Public zero-alloc primitive readouts for DrawScope / WeftLayerScope / WeftTextSweep
    public var positionExactMs: Double = 0.0
        private set
    public val positionMs: Long
        get() = positionExactMs.toLong()
    public var durationMs: Long = 0L
        private set
    public var speed: Float = 1.0f
        private set
    public var isPlaying: Boolean = false
        private set
    public var isBuffering: Boolean = false
        private set
    public var seekEpoch: Int = 0
        private set
    public var lastFrameTimeNanos: Long = Long.MIN_VALUE
        private set

    /** Normalized playback progress in [0f..1f] (returns 0f when durationMs <= 0). */
    public val progress: Float
        get() {
            val dur = durationMs
            return if (dur > 0L) (positionExactMs / dur.toDouble()).toFloat().coerceIn(0f, 1f) else 0f
        }

    /** True if the producer has stalled beyond maxExtrapolationMs while isPlaying == true. */
    public var isExtrapolationCapped: Boolean = false
        private set

    /**
     * Ingests a newly claimed slot buffer from [WeftPlayheadChannel].
     * Call immediately when `reader.claimNext(activeSlot) >= 0`.
     */
    public fun ingestSlot(buf: ByteBuffer, prodTsNs: Long, frameTimeNanos: Long): Boolean {
        val pos = WeftPlayheadLayout.readPositionMs(buf)
        val dur = WeftPlayheadLayout.readDurationMs(buf)
        val spd = WeftPlayheadLayout.readSpeed(buf)
        val flags = WeftPlayheadLayout.readFlags(buf)
        val epoch = WeftPlayheadLayout.readSeekEpoch(buf)

        return ingestValues(
            reportedPositionMs = pos,
            reportedDurationMs = dur,
            reportedSpeed = spd,
            playing = WeftPlayheadLayout.isPlaying(flags),
            buffering = (flags and WeftPlayheadLayout.FLAG_BUFFERING) != 0,
            epoch = epoch,
            prodTsNs = prodTsNs,
            frameTimeNanos = frameTimeNanos,
        )
    }

    /** Primitive-only entry point for deterministic JVM unit tests and custom channels. */
    public fun ingestValues(
        reportedPositionMs: Long,
        reportedDurationMs: Long,
        reportedSpeed: Float,
        playing: Boolean,
        buffering: Boolean = false,
        epoch: Int = 0,
        prodTsNs: Long,
        frameTimeNanos: Long,
    ): Boolean {
        val isFirst = !hasSample
        val epochChanged = isFirst || (epoch != lastSeekEpoch)
        val stateChanged = isFirst ||
            (playing != isPlaying) ||
            (reportedDurationMs != durationMs) ||
            (buffering != isBuffering)

        hasSample = true
        reportedMs = reportedPositionMs.coerceAtLeast(0L)
        durationMs = reportedDurationMs
        speed = if (reportedSpeed.isFinite() && reportedSpeed > 0f) reportedSpeed else 1.0f
        isPlaying = playing
        isBuffering = buffering
        seekEpoch = epoch
        lastSeekEpoch = epoch
        reportedProdTsNs = prodTsNs

        val advanced = stepInternal(frameTimeNanos, forceSnap = epochChanged)
        return advanced || stateChanged || epochChanged
    }

    /**
     * Advances extrapolation on an intermediate VSYNC frame when `claimNext()` returned `-1`.
     *
     * @return `true` iff the visual position changed and the caller MUST invoke `invalidateDraw()`.
     *         Returns `false` immediately when `!isPlaying` or when capped during a producer stall
     *         (0% wasted GPU/draw work).
     */
    public fun stepIntermediateFrame(frameTimeNanos: Long): Boolean {
        if (!hasSample || !isPlaying || isBuffering) {
            lastFrameTimeNanos = frameTimeNanos
            return false
        }
        return stepInternal(frameTimeNanos, forceSnap = false)
    }

    private fun stepInternal(frameTimeNanos: Long, forceSnap: Boolean): Boolean {
        val prevExact = positionExactMs
        val prevFrameNs = lastFrameTimeNanos
        lastFrameTimeNanos = frameTimeNanos

        val cfg = config
        val rawElapsedMs = if (isPlaying && !isBuffering) {
            ((frameTimeNanos - reportedProdTsNs).coerceAtLeast(0L)) * 1e-6
        } else {
            0.0
        }

        val capped = isPlaying && !isBuffering && (rawElapsedMs >= cfg.maxExtrapolationMs)
        isExtrapolationCapped = capped
        val clampedElapsedMs = min(rawElapsedMs, cfg.maxExtrapolationMs)

        val rawTarget = reportedMs.toDouble() + clampedElapsedMs * speed.toDouble()
        val targetMs = clampToDuration(rawTarget, durationMs)

        val nextExact: Double = when {
            forceSnap || !isPlaying || isBuffering || cfg.catchUpMs <= 0.0 -> targetMs
            abs(targetMs - prevExact) > cfg.snapThresholdMs -> targetMs
            else -> {
                val dtMs = if (prevFrameNs != Long.MIN_VALUE && frameTimeNanos > prevFrameNs) {
                    ((frameTimeNanos - prevFrameNs) * 1e-6).coerceAtMost(100.0)
                } else {
                    0.0
                }
                // Velocity-feedforward PLL: 0 steady-state lag + exponential error correction
                val effectiveVelocity = if (capped) 0.0 else speed.toDouble()
                val predicted = clampToDuration(prevExact + dtMs * effectiveVelocity, durationMs)
                val alpha = if (dtMs > 0.0) 1.0 - exp(-dtMs / cfg.catchUpMs) else 1.0
                val corrected = predicted + (targetMs - predicted) * alpha
                val bounded = clampToDuration(corrected, durationMs)

                if (cfg.monotonicWhilePlaying) max(prevExact, bounded) else bounded
            }
        }

        positionExactMs = nextExact
        return forceSnap || abs(nextExact - prevExact) > POSITION_EPSILON_MS
    }

    public fun reset() {
        hasSample = false
        positionExactMs = 0.0
        durationMs = 0L
        speed = 1.0f
        isPlaying = false
        isBuffering = false
        seekEpoch = 0
        lastSeekEpoch = Int.MIN_VALUE
        lastFrameTimeNanos = Long.MIN_VALUE
        isExtrapolationCapped = false
    }

    private companion object {
        const val POSITION_EPSILON_MS = 1e-3 // 1 microsecond change threshold

        fun clampToDuration(valueMs: Double, durMs: Long): Double {
            val nonNeg = max(0.0, valueMs)
            return if (durMs > 0L) min(nonNeg, durMs.toDouble()) else nonNeg
        }
    }
}
```

---

## 3. VSYNC Scheduling & Idle Power Trade-Off Analysis

When `claimNext(activeSlot)` returns `-1` (no new slot published on this VSYNC), `BaseWeftDrawNode` obeys a strict three-branch rule:

| Channel State | `invalidateDraw()` Fired? | `Choreographer` Re-Posted? | Power & UX Impact |
| :--- | :---: | :---: | :--- |
| **`isPlaying == true`** & `!isExtrapolationCapped` | **Yes (120 Hz)** | **Yes** | Silky 120 Hz motion from a 20 Hz producer; $0$ recompositions, $0\text{ B/frame}$ |
| **`isPlaying == true`** & `isExtrapolationCapped` (buffering stall) | **No** | Yes (polls `claimNext` @ ~30 ns) | $0\%$ GPU/draw work while stalled; instant resume on next slot |
| **`isPlaying == false`** (`WeftIdlePolicy.Continuous`) | **No** | Yes (polls `claimNext` @ ~30 ns) | $0\%$ GPU/draw work; **zero wake-up race** on scrub/resume even for pure C11 native producers without wake hooks; minor LTPO refresh-rate pin (~40–100 mW while paused on screen) |
| **`isPlaying == false`** (`WeftIdlePolicy.AutoPark(12, playheadChannel)`) | **No** | **No (parks after 100 ms)** | **$0$ VSYNC wakeups/sec**, allows LTPO 120 Hz $\rightarrow$ 10/60 Hz step-down & CPU C-state sleep; `WeftPlayheadChannel.publish()` / `publishSeek()` wakes UI via pre-allocated `Runnable` in $\le 1$ VSYNC with Dekker race closure |

**Recommendation:** Default `Modifier.weftPlayheadCanvas(channel, ...)` to `WeftIdlePolicy.AutoPark(idleFrames = 12, wakeChannel = channel)` because `WeftPlayheadChannel` is a Kotlin publisher with built-in zero-alloc Dekker wake signaling—giving **both** instant paused-scrub wake AND zero idle VSYNC drain! Keep `WeftIdlePolicy.Continuous` as the default for raw `Modifier.weftCanvasScope(reader, ...)` where the producer might be an external C11 thread.

---

## 4. Shared `BaseWeftDrawNode` & `Modifier.weftCanvasScope` (`dev.weft:weft-compose`)

### 4.1 Eliminating Choreographer Boilerplate (`BaseWeftDrawNode`)

All draw-phase modifiers (`WeftCanvasNode`, `WeftCanvasScopeNode`, `WeftPlayheadCanvasNode`) inherit one shared internal base class so `Choreographer` lifecycle, `FreshnessRing`, `WeftClaimSource`, `AutoPark`, and `releaseSlot` exist in **exactly one place**:

```kotlin
package dev.weft.compose

import android.view.Choreographer
import androidx.compose.ui.Modifier
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.invalidateDraw
import dev.weft.FreshnessRing
import dev.weft.compose.pacer.WeftClaimSource

/**
 * Shared Choreographer + hazard-pin lifecycle engine for all Weft draw-phase nodes:
 * - [WeftCanvasNode] (raw android.graphics.Canvas)
 * - [WeftCanvasScopeNode] (Compose DrawScope)
 * - [WeftPlayheadCanvasNode] (Compose DrawScope + 20 Hz -> 120 Hz extrapolation)
 */
internal abstract class BaseWeftDrawNode(
    protected var source: WeftSlotSource,
    protected var sourceKey: Any,
    protected var enabled: Boolean,
    protected var idlePolicy: WeftIdlePolicy,
    protected var freshnessRing: FreshnessRing?,
    private val scheduler: WeftFrameScheduler = WeftFrameScheduler.AndroidChoreographer,
) : Modifier.Node(), DrawModifierNode, Choreographer.FrameCallback, WeftClaimSource {

    // CRITICAL: Never allow Compose ModifierNodeElement.update() to trigger layout/measure invalidation.
    override val shouldAutoInvalidate: Boolean = false

    internal var activeSlot: Int = SLOT_NONE
        private set
    protected var activeFrameNanos: Long = 0L
        private set
    protected var activeProdTsNs: Long = 0L
        private set

    override var claimEpoch: Long = 0L
        private set
    override var lastClaimFrameNanos: Long = 0L
        private set

    private var callbackScheduled: Boolean = false
    private var consecutiveIdleFrames: Int = 0

    private val wakeRunnable = Runnable {
        if (isAttached && enabled && !callbackScheduled) {
            consecutiveIdleFrames = 0
            tryImmediateClaim(System.nanoTime())
            scheduleFrame()
        }
    }

    /** Called when a brand-new slot (>= 0) is claimed. Return true to call invalidateDraw(). */
    protected open fun onSlotClaimed(slot: Int, frameTimeNanos: Long, prodTsNs: Long): Boolean = true

    /** Called when claimNext() returned -1. Playhead nodes override this to extrapolate at 120 Hz. */
    protected open fun onIntermediateFrame(frameTimeNanos: Long): Boolean = false

    /** Subclass hook when source swaps or node detaches. */
    protected open fun onResetState() {}

    override fun onAttach() {
        check(source.acquireExclusiveConsumer()) {
            "WeftSlotReader is single-consumer; use rememberWeftFrameHub(reader) for multiple UI nodes."
        }
        consecutiveIdleFrames = 0
        if (enabled) {
            tryImmediateClaim(System.nanoTime())
            scheduleFrame()
        }
    }

    override fun onDetach() {
        unscheduleFrame()
        unregisterWakeHook()
        releaseActiveSlot()
        source.releaseExclusiveConsumer()
        onResetState()
    }

    protected fun updateBaseConfig(
        newSourceKey: Any,
        newSourceFactory: () -> WeftSlotSource,
        newEnabled: Boolean,
        newIdlePolicy: WeftIdlePolicy,
        newFreshnessRing: FreshnessRing?,
        forceRedrawIfActive: Boolean,
    ) {
        val sourceChanged = newSourceKey !== sourceKey
        val enabledChanged = newEnabled != enabled

        freshnessRing = newFreshnessRing
        idlePolicy = newIdlePolicy

        if (sourceChanged) {
            unscheduleFrame()
            unregisterWakeHook()
            releaseActiveSlot()
            source.releaseExclusiveConsumer()
            onResetState()

            sourceKey = newSourceKey
            source = newSourceFactory()
            if (isAttached) {
                check(source.acquireExclusiveConsumer()) {
                    "WeftSlotReader is single-consumer; use rememberWeftFrameHub(reader) for multiple UI nodes."
                }
            }
        }

        enabled = newEnabled
        if (!isAttached) return

        if (!enabled) {
            unscheduleFrame()
            unregisterWakeHook()
            releaseActiveSlot()
            return
        }

        if (sourceChanged || enabledChanged) {
            consecutiveIdleFrames = 0
            tryImmediateClaim(System.nanoTime())
            scheduleFrame()
        } else if (forceRedrawIfActive && activeSlot >= 0) {
            invalidateDraw()
        }
    }

    override fun doFrame(frameTimeNanos: Long) {
        callbackScheduled = false
        if (!isAttached || !enabled) return

        val claimStartNs = if (freshnessRing != null) System.nanoTime() else 0L
        val nextSlot = source.claimNext(activeSlot)

        if (nextSlot == SLOT_CLOSED) {
            activeSlot = SLOT_NONE
            return
        }

        if (nextSlot >= 0) {
            consecutiveIdleFrames = 0
            activeSlot = nextSlot
            activeFrameNanos = frameTimeNanos
            val prodTs = source.slotProdTimestampNs(nextSlot)
            activeProdTsNs = prodTs
            claimEpoch++
            lastClaimFrameNanos = frameTimeNanos
            freshnessRing?.record(frameTimeNanos, prodTs, claimStartNs)

            if (onSlotClaimed(nextSlot, frameTimeNanos, prodTs)) {
                invalidateDraw()
            }
            scheduleFrame()
            return
        }

        // nextSlot == SLOT_NONE (-1): Ask subclass whether intermediate interpolation needs a draw
        if (onIntermediateFrame(frameTimeNanos)) {
            consecutiveIdleFrames = 0
            activeFrameNanos = frameTimeNanos
            invalidateDraw()
            scheduleFrame()
            return
        }

        // Truly idle frame: 0% GPU/draw work; optionally park Choreographer if AutoPark enabled
        val policy = idlePolicy
        if (policy is WeftIdlePolicy.AutoPark && policy.wakeChannel != null) {
            if (++consecutiveIdleFrames >= policy.idleFrames) {
                parkUntilProducerWakes(policy.wakeChannel)
                return
            }
        }
        scheduleFrame()
    }

    private fun tryImmediateClaim(nowNanos: Long) {
        val nextSlot = source.claimNext(activeSlot)
        if (nextSlot >= 0) {
            activeSlot = nextSlot
            activeFrameNanos = nowNanos
            val prodTs = source.slotProdTimestampNs(nextSlot)
            activeProdTsNs = prodTs
            claimEpoch++
            lastClaimFrameNanos = nowNanos
            if (onSlotClaimed(nextSlot, nowNanos, prodTs)) {
                invalidateDraw()
            }
        }
    }

    private fun parkUntilProducerWakes(wakeChannel: WeftWakeable) {
        releaseActiveSlot()
        wakeChannel.armWakeCallback(wakeRunnable)
        // Dekker re-check eliminates publish-vs-park race window
        val lateSlot = source.claimNext(SLOT_NONE)
        if (lateSlot >= 0) {
            wakeChannel.disarmWakeCallback(wakeRunnable)
            activeSlot = lateSlot
            activeFrameNanos = System.nanoTime()
            val prodTs = source.slotProdTimestampNs(lateSlot)
            activeProdTsNs = prodTs
            claimEpoch++
            lastClaimFrameNanos = activeFrameNanos
            if (onSlotClaimed(lateSlot, activeFrameNanos, prodTs)) {
                invalidateDraw()
            }
            scheduleFrame()
        }
    }

    private fun scheduleFrame() {
        if (!callbackScheduled && isAttached && enabled) {
            callbackScheduled = true
            scheduler.postFrameCallback(this)
        }
    }

    private fun unscheduleFrame() {
        if (callbackScheduled) {
            callbackScheduled = false
            scheduler.removeFrameCallback(this)
        }
    }

    private fun unregisterWakeHook() {
        val policy = idlePolicy
        if (policy is WeftIdlePolicy.AutoPark) {
            policy.wakeChannel?.disarmWakeCallback(wakeRunnable)
        }
    }

    private fun releaseActiveSlot() {
        val slot = activeSlot
        if (slot >= 0) {
            activeSlot = SLOT_NONE
            source.releaseSlot(slot)
        }
    }
}
```

### 4.2 Unboxed Public API (`Modifier.weftCanvasScope` & `Modifier.weftPlayheadCanvas`)

```kotlin
package dev.weft.compose

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.platform.InspectorInfo
import dev.weft.FreshnessRing
import dev.weft.WeftSlotReader
import dev.weft.playhead.WeftPlayheadChannel
import dev.weft.playhead.WeftPlayheadConfig
import dev.weft.playhead.WeftPlayheadExtrapolator
import java.nio.FloatBuffer
import java.nio.IntBuffer

/**
 * Unboxed SAM drawer for [Modifier.weftCanvasScope].
 * Compiles to `(DrawScope, FloatBuffer, IntBuffer, long) -> void` with ZERO `Long` autoboxing!
 *
 * Allocation guidance: Pre-allocate `Path()`, `Paint()`, `Stroke()`, and `FloatArray` outside
 * [draw] via `remember { Path() }`, and call `path.rewind()` inside [draw] to preserve 0 B/frame.
 */
public fun interface WeftCanvasScopeDrawer {
    public fun DrawScope.draw(floats: FloatBuffer, ints: IntBuffer, frameTimeNanos: Long)
}

/**
 * Unboxed SAM drawer for [Modifier.weftPlayheadCanvas].
 * Compiles to `(DrawScope, long, long, boolean) -> void` with ZERO `Long` / `Boolean` autoboxing!
 */
public fun interface WeftPlayheadDrawer {
    public fun DrawScope.draw(positionMs: Long, durationMs: Long, isPlaying: Boolean)
}

/**
 * Extended zero-alloc SAM drawer exposing sub-millisecond `positionExactMs: Double`,
 * `progress: Float`, and `speed: Float` via the node-owned [WeftPlayheadExtrapolator].
 */
public fun interface WeftPlayheadExactDrawer {
    public fun DrawScope.draw(playhead: WeftPlayheadExtrapolator)
}

/**
 * Compose [DrawScope] variant of [Modifier.weftCanvas].
 *
 * Runs [onDraw] directly with `ContentDrawScope` as receiver on new Weft slots with
 * 0 recompositions, 0 layout passes, and 0 B/frame allocation.
 */
public fun Modifier.weftCanvasScope(
    reader: WeftSlotReader,
    enabled: Boolean = true,
    idlePolicy: WeftIdlePolicy = WeftIdlePolicy.Continuous,
    freshnessRing: FreshnessRing? = null,
    drawContentAfter: Boolean = false,
    onDraw: WeftCanvasScopeDrawer,
): Modifier = this then WeftCanvasScopeElement(
    sourceKey = reader,
    sourceFactory = { WeftSlotReaderSource(reader) },
    enabled = enabled,
    idlePolicy = idlePolicy,
    freshnessRing = freshnessRing,
    drawContentAfter = drawContentAfter,
    onDraw = onDraw,
)

/**
 * 20 Hz -> 120 Hz extrapolated playhead [DrawScope] modifier.
 *
 * - Redraws at 120 Hz while `isPlaying == true` (up to `config.maxExtrapolationMs`).
 * - Emits 0 GPU draws when `isPlaying == false` or during buffering stalls.
 * - Defaults to [WeftIdlePolicy.AutoPark] using [channel]'s zero-alloc wake hook.
 */
public fun Modifier.weftPlayheadCanvas(
    reader: WeftSlotReader,
    config: WeftPlayheadConfig = WeftPlayheadConfig.Sweep,
    enabled: Boolean = true,
    idlePolicy: WeftIdlePolicy = WeftIdlePolicy.Continuous,
    freshnessRing: FreshnessRing? = null,
    onDraw: WeftPlayheadDrawer,
): Modifier = this then WeftPlayheadCanvasElement(
    sourceKey = reader,
    sourceFactory = { WeftSlotReaderSource(reader) },
    config = config,
    enabled = enabled,
    idlePolicy = idlePolicy,
    freshnessRing = freshnessRing,
    primitiveDrawer = onDraw,
    exactDrawer = null,
)

/** Convenience Composable helper managing reader lifecycle + AutoPark automatically for a [WeftPlayheadChannel]. */
@Composable
public fun Modifier.weftPlayheadCanvas(
    channel: WeftPlayheadChannel,
    config: WeftPlayheadConfig = WeftPlayheadConfig.Sweep,
    enabled: Boolean = true,
    freshnessRing: FreshnessRing? = null,
    onDraw: WeftPlayheadDrawer,
): Modifier {
    val reader = remember(channel) { channel.createReader() }
    DisposableEffect(reader) { onDispose { reader.close() } }
    return this.weftPlayheadCanvas(
        reader = reader,
        config = config,
        enabled = enabled,
        idlePolicy = WeftIdlePolicy.AutoPark(idleFrames = 12, wakeChannel = channel),
        freshnessRing = freshnessRing,
        onDraw = onDraw,
    )
}

/** Exact sub-millisecond overload (recommended for SoundCloudWaveform & high-DPI scrubbers). */
public fun Modifier.weftPlayheadCanvasExact(
    reader: WeftSlotReader,
    config: WeftPlayheadConfig = WeftPlayheadConfig.Steady,
    enabled: Boolean = true,
    idlePolicy: WeftIdlePolicy = WeftIdlePolicy.Continuous,
    freshnessRing: FreshnessRing? = null,
    onDraw: WeftPlayheadExactDrawer,
): Modifier = this then WeftPlayheadCanvasElement(
    sourceKey = reader,
    sourceFactory = { WeftSlotReaderSource(reader) },
    config = config,
    enabled = enabled,
    idlePolicy = idlePolicy,
    freshnessRing = freshnessRing,
    primitiveDrawer = null,
    exactDrawer = onDraw,
)

// --- Thin Specialization Nodes (~35 LOC each, zero duplicated Choreographer code) ---

internal class WeftCanvasScopeNode(
    source: WeftSlotSource,
    sourceKey: Any,
    enabled: Boolean,
    idlePolicy: WeftIdlePolicy,
    freshnessRing: FreshnessRing?,
    private var drawContentAfter: Boolean,
    private var onDraw: WeftCanvasScopeDrawer,
    scheduler: WeftFrameScheduler = WeftFrameScheduler.AndroidChoreographer,
) : BaseWeftDrawNode(source, sourceKey, enabled, idlePolicy, freshnessRing, scheduler) {

    fun update(
        newSourceKey: Any,
        newSourceFactory: () -> WeftSlotSource,
        newEnabled: Boolean,
        newIdlePolicy: WeftIdlePolicy,
        newFreshnessRing: FreshnessRing?,
        newDrawContentAfter: Boolean,
        newOnDraw: WeftCanvasScopeDrawer,
    ) {
        val changed = (newOnDraw !== onDraw || newDrawContentAfter != drawContentAfter)
        drawContentAfter = newDrawContentAfter
        onDraw = newOnDraw
        updateBaseConfig(newSourceKey, newSourceFactory, newEnabled, newIdlePolicy, newFreshnessRing, changed)
    }

    override fun ContentDrawScope.draw() {
        val slot = activeSlot
        if (slot >= 0) {
            with(onDraw) {
                draw(source.floatView(slot), source.intView(slot), activeFrameNanos)
            }
        }
        if (drawContentAfter) drawContent()
    }
}

internal class WeftPlayheadCanvasNode(
    source: WeftSlotSource,
    sourceKey: Any,
    config: WeftPlayheadConfig,
    enabled: Boolean,
    idlePolicy: WeftIdlePolicy,
    freshnessRing: FreshnessRing?,
    private var primitiveDrawer: WeftPlayheadDrawer?,
    private var exactDrawer: WeftPlayheadExactDrawer?,
    scheduler: WeftFrameScheduler = WeftFrameScheduler.AndroidChoreographer,
) : BaseWeftDrawNode(source, sourceKey, enabled, idlePolicy, freshnessRing, scheduler) {

    internal val extrapolator = WeftPlayheadExtrapolator(config)

    override fun onSlotClaimed(slot: Int, frameTimeNanos: Long, prodTsNs: Long): Boolean {
        return extrapolator.ingestSlot(source.byteView(slot), prodTsNs, frameTimeNanos)
    }

    override fun onIntermediateFrame(frameTimeNanos: Long): Boolean {
        return extrapolator.stepIntermediateFrame(frameTimeNanos)
    }

    override fun onResetState() {
        extrapolator.reset()
    }

    override fun ContentDrawScope.draw() {
        val exact = exactDrawer
        if (exact != null) {
            with(exact) { draw(extrapolator) }
            return
        }
        val prim = primitiveDrawer
        if (prim != null) {
            with(prim) {
                draw(extrapolator.positionMs, extrapolator.durationMs, extrapolator.isPlaying)
            }
        }
    }
}
```

### 4.3 Multi-Widget Playhead Coherence (`WeftPlayheadHub`)
On `NowPlayingScreen`, up to 4 playhead widgets can be visible simultaneously (`WavySeekBar` + `MiniPlayerWavyProgressRing` + `AppleMusicLyricStrip` + `LyricsView` + `WeftDiscreteIntEffect`). Instead of consuming 4 hazard pins, extend `WeftFrameHub` (from Workstream 1) with an optional `extrapolator: WeftPlayheadExtrapolator?` so **one** `WeftSlotReader` and **one** `Choreographer` tick drive every visible progress bar, waveform, and lyric row with **identical sub-millisecond `positionExactMs`**.

---

## 5. Streamify Production Integration Blueprints

### 5.1 Player Producer Bridge (Media3 / ExoPlayer $\rightarrow$ `WeftPlayheadChannel`)

```kotlin
// Inside PlaybackService / Media3 polling loop (~20 Hz while playing, plus immediate onPlayerEvent):
playheadChannel.publish(
    positionMs = player.currentPosition,
    durationMs = player.duration,               // C.TIME_UNSET (< 0) safely handled by extrapolator
    speed = player.playbackParameters.speed,    // Full 0.5x..2.0x speed support
    isPlaying = player.isPlaying,
    isBuffering = player.playbackState == Player.STATE_BUFFERING,
    discontinuity = false,
    prodTsNs = System.nanoTime(),               // Exact sample clock — 0 frame arrival guessing!
)

// On ExoPlayer Player.Listener.onPositionDiscontinuity / onMediaItemTransition:
playheadChannel.publishSeek(
    positionMs = newPosition.positionMs,
    durationMs = player.duration,
    speed = player.playbackParameters.speed,
    isPlaying = player.isPlaying,
)
```

### 5.2 `WavySeekBar.kt` & `MiniPlayerWavyProgressRing` (Zero Rewrite of Compose `Path` / `Brush`)

```kotlin
val wavePath = remember { Path() }
val activeStroke = remember(density) { Stroke(width = with(density) { 3.dp.toPx() }, cap = StrokeCap.Round) }

Box(
    modifier = Modifier
        .fillMaxWidth()
        .height(24.dp)
        .weftPlayheadCanvas(
            channel = playheadChannel,
            config = WeftPlayheadConfig.Sweep,
        ) { positionMs, durationMs, isPlaying ->
            // Runs in DrawScope at 120 Hz while playing, 0 draws when paused, 0 B/frame!
            val fraction = if (durationMs > 0L) (positionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f) else 0f
            val activeWidth = size.width * fraction
            val phaseRad = (positionMs * 0.006f)

            wavePath.rewind() // NEVER allocate Path() here!
            buildSineWavePath(wavePath, activeWidth, size.height * 0.5f, amplitudePx, phaseRad)

            drawLine(trackBrush, Offset(activeWidth, center.y), Offset(size.width, center.y), activeStroke.width)
            drawPath(wavePath, activeBrush, style = activeStroke)
        }
)
```

### 5.3 `SoundCloudWaveform.kt` (Replaces `rememberSteadyPlayhead` Coroutine)

```kotlin
Box(
    modifier = Modifier
        .fillMaxWidth()
        .height(64.dp)
        .weftPlayheadCanvasExact(
            reader = waveformReader,
            config = WeftPlayheadConfig.Steady, // 3000 ms catchUpMs with ZERO steady-state lag!
            idlePolicy = WeftIdlePolicy.AutoPark(idleFrames = 12, wakeChannel = playheadChannel),
        ) { playhead ->
            // Uses sub-ms Double progress for silky 120 Hz waveform bar scrolling
            drawSoundCloudBars(
                amplitudes = precomputedAmplitudes,
                progress = playhead.progress,
                playedBrush = accentBrush,
                unplayedBrush = mutedBrush,
            )
        }
)
```

### 5.4 Direct Plug-In to Workstream 3 (`WeftTextSweep` & `WeftTimestampIndex`)
Because `WeftPlayheadLayout` stores `positionMs: Long` at byte offset `0` and `flags` at offset `20` in the exact same `WeftSlotChannel`, `LyricsView` and `AppleMusicLyricStrip` read straight from the shared `WeftPlayheadChannel` via a singleton `WeftPlayheadExtractor`—eliminating `SharedViewModel.timeline` collection across all 6 player screens (`NowPlayingContentSpotify`, `NowPlayingExpressiveCards`, `NowPlayingContentSoundCloud`, `FullscreenPlayer`, `MiniPlayer`, `AppleMusicLyricStrip`).

---

## 6. Complexity Budget ("What We Are NOT Building")

* **No JNI-level C11 playhead extrapolation:** Floating-point PLL extrapolation (`1 - exp(-dt/tau)`) runs once per VSYNC (~15 ns in ART JIT) on the UI thread; pushing it into C11 adds JNI signature surface with zero measurable latency gain.
* **No `MutableState` / `StateFlow` mirror inside `WeftPlayheadChannel`:** Numeric time labels (`01:24 / 03:45`) that only change once per second should use Workstream 3's `rememberWeftDiscreteInt(playheadHub) { _, ints, _, _ -> (posMs / 1000L).toInt() }` (1 recomposition/sec instead of 20–120/sec), keeping the channel 100% Compose-free.
* **No backwards playback ($speed < 0$) support in v1:** Clamped to positive playback speeds (`> 0f`); easy to unlock later if scrub-reverse audio is ever added.

---

## 7. Phased Rollout & Rollback Plan

1. **Phase 1 — `weft-core` (`WeftPlayheadLayout`, `WeftPlayheadChannel`, `WeftPlayheadConfig`, `WeftPlayheadExtrapolator`):**
   - Pure JVM/Kotlin additions with 100% unit-test coverage.
   - *Rollback:* Additive; zero impact on existing `WeftSlotChannel` callers.
2. **Phase 2 — `weft-compose` (`BaseWeftDrawNode` refactor + `Modifier.weftCanvasScope` + `Modifier.weftPlayheadCanvas`):**
   - Refactor `WeftCanvasNode` onto `BaseWeftDrawNode` (verified against existing `WeftCanvasNodeTest.kt`).
   - Add `WeftCanvasScopeNode` and `WeftPlayheadCanvasNode`.
   - *Rollback:* Purely additive public modifiers; `WeftCanvasNode` external API unchanged.
3. **Phase 3 — Streamify Migration:**
   - Wire `WeftPlayheadChannel` into `PlaybackService` (single producer).
   - Migrate in order: `MiniPlayerWavyProgressRing` $\rightarrow$ `WavySeekBar` / `ProgressRail` $\rightarrow$ `SoundCloudWaveform` $\rightarrow$ remove `rememberSweepPlayhead`, `rememberSteadyPlayhead`, and `SharedViewModel.timeline` over-collection across all 6 player screens.

---

## 8. Verification, Tests & Documentation Matrix (per `AGENTS.md`)

### 8.1 Unit & Compose Test Suite (`weft-core/src/test/` & `weft-compose/src/test/`)

| Test Suite & Case | Falsifiable Assertion |
| :--- | :--- |
| **`WeftPlayheadExtrapolatorTest.kt` (`weft-core`)** | |
| `extrapolatesAt1xAnd1_5xAnd0_5xSpeed` | Report `10_000 ms` at `t=0`; step `dt=100 ms` $\rightarrow$ `10_100.0`, `10_150.0`, `10_050.0` ($\pm 0.01\text{ ms}$). |
| `zeroSteadyStateLag_inSteady3000msMode` | Feed 20 Hz ticks at `1.0x` for 10 s under `WeftPlayheadConfig.Steady` (`catchUpMs = 3000.0`) $\rightarrow$ `|positionExactMs - truePosMs| < 0.1 ms` (proves feedforward PLL eliminates 3 s lag!). |
| `capsAtMaxExtrapolationMs_andSuppressesStallRedraws` | Freeze producer for 2 s with `maxExtrapolationMs = 250.0` $\rightarrow$ position caps at `reported + 250.0`, and subsequent `stepIntermediateFrame()` calls return `false`. |
| `pausedFreezesPosition_andSuppressesIntermediateRedraw` | `isPlaying = false` $\rightarrow$ `stepIntermediateFrame()` returns `false` across 120 frames; position stays exact to `reportedMs`. |
| `seekEpoch_andSnapThreshold_snapImmediatelyIncludingBackward` | Backward seek of `-5 ms` with bumped `seekEpoch` snaps on next frame even with `monotonicWhilePlaying = true`. Jump of `-600 ms` without epoch bump snaps via `snapThresholdMs = 500.0`. |
| `monotonicMode_preventsBackwardJitter` | Playing forward at `10_040 ms`; jittered report arrives with target `10_028 ms` (same `seekEpoch`) $\rightarrow$ next position $\ge 10\_040\text{ ms}$ across all subsequent frames. |
| `handlesUnsetDurationAndNegativeClockSkew` | `durationMs = Long.MIN_VALUE + 1` (`C.TIME_UNSET`) and `frameTimeNanos < prodTsNs` $\rightarrow$ no exception, `progress == 0f`, position $\ge 0$. |
| **`WeftCanvasScopeNodeTest.kt` (`weft-compose`)** | |
| `staticMode_drawsOnlyOnNewSlots_andReleasesOnDetach` | 10 `doFrame`s with `-1` $\rightarrow$ `0` `invalidateDraw()`; 1 new slot $\rightarrow$ `1` `invalidateDraw()`; `onDetach()` calls `releaseSlot` and unschedules `Choreographer`. |
| `playheadMode_redraws120HzWhilePlaying_zeroDrawsWhenPaused` | Publish 1 slot (`isPlaying = true`), tick 6 intermediate `doFrame`s (8.33 ms apart) $\rightarrow$ `6` `invalidateDraw()`s; publish `isPlaying = false`, tick 20 `doFrame`s $\rightarrow$ `0` additional `invalidateDraw()`s. |
| `autoPark_stopsChoreographerWhenPaused_andWakesOnScrub` | Pause for 15 frames $\rightarrow$ `scheduler.hasPendingCallback == false`; call `channel.publishSeek(...)` $\rightarrow$ callback wakes and updates immediately. |

### 8.2 Documentation & Script Gate (Same PR)
* Update **`docs/systems/S02-weft-core.md`** and **`docs/systems/S03-jni-bridge.md`**: document `WeftPlayheadLayout` (32-byte little-endian binary contract), `WeftPlayheadChannel`, `WeftPlayheadConfig` presets, and the velocity-feedforward PLL math.
* Update **`docs/systems/S04-compose-heddle.md`**: document `BaseWeftDrawNode`, `Modifier.weftCanvasScope`, `Modifier.weftPlayheadCanvas`, unboxed SAM drawer allocation discipline (`remember { Path() }` + `path.rewind()`), and the `Continuous` vs. `AutoPark` paused-polling trade-off.
* Run documentation verification gate:
  ```bash
  python3 scripts/verify_docs.py
  ```

### 8.3 On-Device Profiling & Allocation Gate (Vivo V2336 — Android 16, 120 Hz)

| Metric | Measurement Source | Pass Threshold |
| :--- | :--- | :--- |
| **120 Hz `weftPlayheadCanvas` hot-path allocation** | JVMTI `libweft_alloc_audit.so` (`main` thread, 8 s @ 20 Hz producer / 120 Hz UI) | **$0\text{ B/frame}$** ($0$ `Long`, `Boolean`, `Path`, or `Paint` allocations) |
| **Recompositions during playback** | Compose counter on `NowPlayingScreen` (60 s playback) | **$1$ total** ($0$ on 20 Hz ticks; $\le 1/\text{sec}$ only in isolated `01:24` text leaf if using `rememberWeftDiscreteInt`) |
| **Paused GPU & VSYNC overhead** | `dumpsys gfxinfo` + Perfetto `Choreographer#doFrame` (5 s paused) | **$0$ frames drawn**; **$0$ `Choreographer` wakeups** under `AutoPark` |
| **Frame pacing (`WavySeekBar` + `SoundCloudWaveform`)** | `adb shell dumpsys gfxinfo <pkg> framestats` | $\ge 98\%$ of 120 Hz VSYNCs captured while playing, p50 $\le 2.5\text{ ms}$, p99 $\le 6.0\text{ ms}$ |