---
name: weft-playhead
description: >-
  Wire WeftPlayheadChannel, WeftPlayheadConfig presets (Direct/Sweep/Steady),
  Modifier.weftPlayheadCanvas, and Modifier.weftPlayheadCanvasExact to bridge
  20 Hz ExoPlayer/Media3/audio position ticks to 120 Hz waveforms, seekbars,
  and progress rings with zero allocations and zero paused GPU draws.
---

# Weft Playhead: 20 Hz Player to 120 Hz Extrapolation

Load `weft` for Gradle setup and global invariants. `WeftPlayheadChannel` packs a cache-line-aligned 32-byte struct (`WeftPlayheadLayout`) into the 8-slot lock-free ring and implements `WeftWakeable` + `AutoCloseable`, letting consumers share **one** channel across seekbars, waveforms, karaoke lyrics, and active-line observers.

## 1. Wire `PlaybackService` / Audio Engine as Single Producer

1. Instantiate **one** channel in the playback controller/service (`maxReaders = 4`, max 6):
```kotlin
val playheadChannel = WeftPlayheadChannel(maxReaders = 4) // close() in onDestroy / release
```
2. On every ~20 Hz player tick, call `publish(...)` (`0 B` allocated; handles `C.TIME_UNSET` / `durationMs <= 0` safely):
```kotlin
playheadChannel.publish(
    positionMs = player.currentPosition,
    durationMs = player.duration,
    speed = player.playbackParameters.speed,
    isPlaying = player.isPlaying,
    isBuffering = player.playbackState == Player.STATE_BUFFERING,
)
```
3. On explicit user seeks, track switches, or loop wraps, call `publishSeek(...)` (bumps `seekEpoch` for instant backward snaps and immediately wakes any parked UI via `wakeIfParked()`):
```kotlin
playheadChannel.publishSeek(
    positionMs = targetMs,
    durationMs = player.duration,
    speed = player.playbackParameters.speed,
    isPlaying = player.isPlaying,
)
```

## 2. 32-Byte Binary Layout (`WeftPlayheadLayout`)

Shared across `weftPlayheadCanvas*`, `WeftTextSweep`, and `WeftTimestampIndex`:

| Byte Offset | Size | Type | Field | Notes |
|---|---|---|---|---|
| `0` | 8 B | `Long` | `positionMs` | Reconstruct from `ints`: `(ints.get(0).toLong() and 0xFFFF_FFFFL) or (ints.get(1).toLong() shl 32)` |
| `8` | 8 B | `Long` | `durationMs` | `<= 0` means unknown / live stream (`progress` stays `0f`) |
| `16` | 4 B | `Float` | `speed` | Clamped to `1.0f` if non-finite or `<= 0f` |
| `20` | 4 B | `Int` | `flags` | Bit 0 `FLAG_PLAYING`, Bit 1 `FLAG_DISCONTINUITY`, Bit 2 `FLAG_BUFFERING` |
| `24` | 4 B | `Int` | `seekEpoch` | Incremented on every `publishSeek` / `discontinuity = true` |
| `28` | 4 B | `Int` | `reserved` | `0` in v1 |

Producer timestamp `prodTsNs` lives in the C11 slot header (`slotProdTimestampNs`), never inside the 32-byte payload.

## 3. Pick the Right `WeftPlayheadConfig` Preset

| Preset | Params (`maxExtrap / catchUp / snap / monotonic`) | Use For |
|---|---|---|
| `WeftPlayheadConfig.Direct` | `250 / 0 / 0 / false` | Numeric timers, exact raw rails (no smoothing) |
| `WeftPlayheadConfig.Sweep` | `250 / 150 / 500 / true` | Seekbars, progress rings, lyrics sweep (tight catch-up) |
| `WeftPlayheadConfig.Steady` | `1000 / 3000 / 2000 / true` | `SoundCloudWaveform` & continuous-scroll visuals (velocity-feedforward PLL, `0.0 ms` steady-state lag) |

- While `isPlaying == false` or `isBuffering == true`, or once stalled past `maxExtrapolationMs`, `stepIntermediateFrame()` returns `false` -> **0 GPU draws** and `AutoPark` stops VSYNC polling after 12 idle frames.

## 4. Wire UI Consumers (Note the Overload Split!)

### 4.1 Seekbars & Rings (`Modifier.weftPlayheadCanvas(channel)`)
The `@Composable` channel overload auto-creates/disposes its `WeftSlotReader` AND wires `WeftIdlePolicy.AutoPark(idleFrames = 12, wakeChannel = channel)`:
```kotlin
val wavePath = remember { Path() }

Canvas(
    modifier = Modifier
        .fillMaxWidth()
        .height(36.dp)
        .weftPlayheadCanvas(
            channel = playheadChannel,
            config = WeftPlayheadConfig.Sweep,
        ) { positionMs, durationMs, isPlaying -> // unboxed WeftPlayheadDrawer SAM
            val progress = if (durationMs > 0L) (positionMs.toFloat() / durationMs).coerceIn(0f, 1f) else 0f
            wavePath.rewind()
            // Build waveform / arc in place and draw...
        }
) {}
```

### 4.2 High-DPI Waveforms (`Modifier.weftPlayheadCanvasExact(reader)`)
`weftPlayheadCanvasExact` has **only a `reader` overload** (no `channel` overload). Always manage the reader lifecycle and pass `wakeChannel = playheadChannel` explicitly:
```kotlin
val reader = remember(playheadChannel) { playheadChannel.createReader() }
DisposableEffect(reader) { onDispose { (reader as? AutoCloseable)?.close() } }

Canvas(
    modifier = Modifier
        .fillMaxWidth()
        .height(48.dp)
        .weftPlayheadCanvasExact(
            reader = reader,
            config = WeftPlayheadConfig.Steady,
            idlePolicy = WeftIdlePolicy.AutoPark(idleFrames = 12, wakeChannel = playheadChannel),
        ) { playhead -> // unboxed WeftPlayheadExactDrawer SAM
            // playhead.positionExactMs (Double), playhead.progress (Float 0..1), playhead.isPlaying
        }
) {}
```
