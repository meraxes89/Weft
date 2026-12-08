# Weft Consumer Integration Guide (KMP `commonMain` & Streamify Adoption)

This playbook is the complete integration manual for downstream Compose Multiplatform and Android teams adopting `dev.weft:weft-*` (`0.3.0+`) in production hot paths.

> **Architecture at a glance:** Compose & layout run **once** on mount. On every VSYNC, Weft claims pre-mapped lock-free slot memory (`0 B/frame`, wait-free on Android C11 `@CriticalNative`) and drives `GraphicsLayer` (`RenderNode`), AGSL/SkSL `RuntimeShader`, `Canvas` text sweeps, and extrapolated `DrawScope` graphics directly — **zero Snapshot locks, zero recompositions, zero measures, zero layouts.**

---

## 1. Gradle KMP & Maven Setup (`0.3.0+`)

### 1.1 Add GitHub Packages Repository
In your `settings.gradle.kts`:

```kotlin
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        maven {
            name = "GitHubPackages"
            url = uri("https://maven.pkg.github.com/meraxes89/Weft")
            credentials {
                username = System.getenv("GITHUB_ACTOR") ?: providers.gradleProperty("gpr.user").orNull
                password = System.getenv("GITHUB_TOKEN") ?: providers.gradleProperty("gpr.key").orNull
            }
        }
    }
}
```

### 1.2 Declare Dependencies in `commonMain`
Weft publishes full 5-target Gradle Module Metadata (`android`, `jvm`, `iosArm64`, `iosSimulatorArm64`, `wasmJs`) under root coordinates:

```kotlin
// composeApp/build.gradle.kts
kotlin {
    sourceSets {
        commonMain.dependencies {
            implementation(project.dependencies.platform("dev.weft:weft-bom:0.3.0"))
            implementation("dev.weft:weft-core")
            implementation("dev.weft:weft-compose")
        }
    }
}
```

> **Android-only modules:** Standard `com.android.library` / `com.android.application` projects use the exact same coordinates (`dev.weft:weft-core` / `dev.weft:weft-compose`); Gradle Module Metadata resolves the `-android.aar` variant (including `libweft_core.so` for `arm64-v8a`, `armeabi-v7a`, `x86_64`) automatically.

---

## 2. Core Concepts & Lifecycle Rules

### 2.1 Channels, Readers, and the 6-Reader Hazard-Pin Ceiling
- **Producer (`WeftSlotChannel` / `WeftPlayheadChannel`):** Single writer acquires the current write slot (`acquireWriteSlot()`), writes into `floatView(slot)` / `intView(slot)` / `byteView(slot)` using **indexed** puts, and publishes with `publishAndNext(prodTsNs, payloadBytes)`.
- **Reader (`WeftSlotReader`):** Call `channel.createReader()` to obtain an independent hazard-pinned reader.
- **Hard limit (`<= 6` readers per channel):** The underlying 8-slot lock-free ring supports at most **6 concurrent readers**.
  - **Never** create one `WeftSlotReader` per `LazyColumn` row or sibling widget.
  - **Never** share one raw `WeftSlotReader` across multiple standalone `Modifier.weftLayer(reader)` / `Modifier.weftTextSweep` nodes (Weft enforces this at attach time with a fast-fail `IllegalStateException`).
  - **Always** use **`rememberWeftFrameHub(reader)`** when 2+ UI nodes read the same channel — it holds **1** hazard pin and **1** `Choreographer`/`withFrameNanos` callback and fans out to unlimited siblings with same-slot coherence.

### 2.2 `commonMain` Channel Helpers
Use `rememberWeftSlotChannel` / `rememberWeftPlayheadChannel` for UI-scoped channels (`DisposableEffect` calls `close()` automatically), or hold a singleton `WeftPlayheadChannel` in your `PlaybackService` / audio engine and close it on service teardown:

```kotlin
val channel = rememberWeftSlotChannel(slotBytes = 64, maxReaders = 2)
val reader = remember(channel) { channel.createReader() }
DisposableEffect(reader) {
    onDispose { (reader as? AutoCloseable)?.close() }
}
```

### 2.3 Buffer Views (`WeftFloatView`, `WeftIntView`, `WeftByteView`)
On Android and Desktop JVM, `WeftFloatView`, `WeftIntView`, and `WeftByteView` erase directly via `actual typealias` to `java.nio.FloatBuffer`, `IntBuffer`, and `ByteBuffer` (**0 B wrapper allocation**). On iOS and WasmJS, they wrap pre-allocated `ByteArray` slot memory.
- **Always use indexed access:** `floatAt(i)` / `intAt(i)` / `view.get(i)` / `view.put(i, v)` (or `view[i] = v`).
- **Never mutate `position()` / `limit()`** on shared `floatView`/`intView` buffers or call `.slice()` (allocates a wrapper).

---

## 3. Power 1: Transforms, Alpha & Blur (`Modifier.weftLayer`)

Replaces `animateFloatAsState` / `animateDpAsState` + `Modifier.graphicsLayer { ... }` + `Modifier.blur(...)` for `MiniPlayerSwipe`, `LiquidGlassTabBar`, `ProgressRail`, and `AppleMusicLyricsLines`.

### 3.1 Single-Node Animated Layer (`LiquidGlassTabBar` / Drag Pill)
Use `enabled` (or `WeftIdlePolicy.AutoPark`) so 120 Hz LTPO displays are **not** pinned at 120 Hz when stationary:

```kotlin
val wakeChannel = remember { WeftAtomicWakeChannel() }

Box(
    modifier = Modifier.weftLayer(
        reader = blobReader,
        enabled = isDragging || isSettling, // 0 idle VSYNCs when false; RenderNode keeps final pose
        idlePolicy = WeftIdlePolicy.AutoPark(idleFrames = 12, wakeChannel = wakeChannel),
    ) {
        // Zero-alloc WeftLayerScope receiver (unboxed primitives, direct GraphicsLayer mutations)
        translationX = floatAt(0)
        scaleX = floatAt(1)
        scaleY = floatAt(2)
        alpha = floatAt(3)
    }
)
```
On the producer thread after publishing into the slot channel, call `wakeChannel.wakeIfParked()` (`1` relaxed atomic load on the fast path; `0 B` allocated).

### 3.2 Shared `LazyColumn` / Sibling Fan-Out (`AppleMusicLyricsLines`, `MiniPlayerSwipe`)
Combine **1 `WeftFrameHub`** + **`WeftBlurCache`** (quantized `RenderEffect` pool, `0 B` after warmup, `null` below `minVisibleRadiusPx` and below API 31):

```kotlin
val hub = rememberWeftFrameHub(
    reader = focusReader,
    idlePolicy = WeftIdlePolicy.AutoPark(idleFrames = 12, wakeChannel = focusWake),
)
val blurCache = remember { WeftBlurCache(maxRadiusPx = 24f, stepPx = 0.5f, minVisibleRadiusPx = 0.5f) }

LazyColumn {
    itemsIndexed(lines, key = { _, line -> line.id }) { index, line ->
        LyricRow(
            modifier = Modifier.weftLayer(hub) {
                // Slot floats pack [focusCenterLine, ...]: compute distance with 0 allocations
                val dist = kotlin.math.abs(index - floatAt(0))
                alpha = (1f - dist * 0.18f).coerceIn(0.28f, 1f)
                renderEffect = blurCache.getOrNull((dist * 2.2f).coerceAtMost(12f))
            }
        )
    }
}
```

---

## 4. Power 2: Shaders, Zero-Copy FFT Textures & Backdrop FBO Pacing

### 4.1 Direct Shader Draw (`Modifier.weftShaderDraw` — Visualizer / Mesh Backdrop)
Mutates shader uniforms in place on a single pre-allocated `Paint` (**strictly `0 B/frame`** on Android 13+ and Skiko):

```kotlin
val fftTexture = remember {
    WeftBitmapTexture(
        width = 1024,
        height = 1,
        format = WeftTextureFormat.ARGB_8888,
        colorMode = WeftTextureColorMode.DATA_RAW, // LINEAR_SRGB + setInputBuffer (no gamma curve!)
    )
}
DisposableEffect(fftTexture) { onDispose { fftTexture.close() } }

Spacer(
    modifier = Modifier
        .fillMaxSize()
        .weftShaderDraw(
            reader = fftReader,
            agslSource = VISUALIZER_AGSL,
            skslSource = VISUALIZER_SKSL, // Optional: omit when AGSL & SkSL are identical
            onFallbackDraw = { canvas, floats, ints, w, h ->
                // Safe 2D Canvas fallback on Android API < 33
            },
        ) {
            // Runs inside WeftUniformScope only when a new slot is claimed
            fftTexture.uploadSlot(epoch = prodTimestampNs, buf = fftReader.byteView(slotIndex), byteOffset = 16)
            setFloat("uResolution", widthPx, heightPx)
            setFloat("uBass", floatAt(0))
            setInputBuffer("uFftData", fftTexture)
        }
)
```

> **CRITICAL Pixel Packing Contract (`WeftTextureFormat.ARGB_8888` + `DATA_RAW`):**
> `Bitmap.copyPixelsFromBuffer` on little-endian ARM64 interprets `ARGB_8888` as **byte order `[R, G, B, A]`**, which is packed `Int` **`0xAABBGGRR`** — **NOT** Android's `Color.argb` (`0xAARRGGBB`)! Pack 4 floats/bytes per bin as `(a shl 24) or (b shl 16) or (g shl 8) or r`.

### 4.2 Subtree `RenderEffect` Mode (`Modifier.weftShaderEffect` — `LiquidGlass`)
Wraps the child subtree into `"content"` using `UniformDirtyTracker` (only calls `createRuntimeShaderEffect` / `ImageFilter.makeRuntimeShader` when a uniform moves beyond `uniformEpsilon` or a bound texture `frameStamp` advances):

```kotlin
Box(
    modifier = Modifier.weftShaderEffect(
        reader = glassReader,
        agslSource = LIQUID_GLASS_AGSL,
        inputShaderName = "content",
        uniformEpsilon = 1e-4f,
        onBlurFallback = {
            // Automatic quantized hardware blur on Android API 31-32
            blurRadiusPx = floatAt(2)
        },
    ) {
        setFloat("uPress", floatAt(0), floatAt(1))
        setFloat("uRefraction", floatAt(2))
    }
) { /* glass content */ }
```

### 4.3 Backdrop FBO Pacing (`WeftClaimGate`)
For heavy backdrop FBO captures (`GraphicsLayer.record {}`), cap capture cadence (e.g., 60 Hz backdrop while glass animates at 120 Hz) with automatic GPU backoff:

```kotlin
val backdropGate = remember {
    WeftClaimGate(
        minIntervalNanos = 16_666_667L, // 60 Hz cap (has 0.5 ms jitter slack built in)
        cadenceDivisor = 2,
        frameBudgetNanos = 6_000_000L,  // > 6 ms capture steps down 2x -> 4x automatically
    )
}
```

---

## 5. Power 3: Karaoke / RichSync Lyrics & Thresholded State Bridge

### 5.1 Killing 50 ms `timeline` Recompositions (`WeftTimestampIndex` + `WeftDiscreteIntEffect`)
Instead of collecting `positionMs` as `State<Long>` at the root of `LyricsView` / `NowPlayingScreen`, extract only discrete line transitions from your existing `WeftFrameHub`:

```kotlin
val lineStartsMs = remember(lyrics) { LongArray(lyrics.size) { lyrics[it].startTimeMs } }
val lineEndsMs = remember(lyrics) { LongArray(lyrics.size) { lyrics[it].endTimeMs } }
val timestampIndex = remember(lineStartsMs, lineEndsMs) {
    WeftTimestampIndex(lineStartsMs, lineEndsMs, tieBreak = WeftTieBreak.LAST)
}

// 0 recompositions on 50 ms ticks; fires ONLY when active line index changes
WeftDiscreteIntEffect(
    hub = playheadHub,
    extractor = WeftIndexExtractor { _, ints, frameTimeNanos, prodTsNs ->
        val baseMs = WeftPlayheadLayout.readFromInts(ints) // or reader byteView offset 0
        timestampIndex.resolve(baseMs)
    },
) { newLineIndex, _ ->
    if (newLineIndex >= 0) {
        listState.animateScrollAndAnchorItemTop(newLineIndex)
    }
}
```
Need an `IntState` for a `01:24` time label or active line badge? Use `rememberWeftDiscreteInt(hub, extractor)` (fires at most 1 recomposition/sec).

### 5.2 Draw-Phase Word Sweep (`Modifier.weftTextSweep`)
Replace 40–110 nested `AnimatedWord` Composables per line with **1** layout leaf (`WeftSweepSegments` + `WeftGlowPalette` + `Modifier.weftTextSweep`). Whole-paragraph shaping (Indic/Devanagari matras, shirorekha, Arabic ligatures, RTL/BiDi) is preserved natively and lifted words punch out via `ClipOp.Difference` with zero ghosting:

```kotlin
val glowPalette = remember(sungColor) {
    WeftGlowPalette(glowColor = sungColor, blurRadiusPx = with(density) { 8.dp.toPx() })
}
val sweepStyle = remember(unsungColor, sungColor, glowPalette) {
    WeftTextSweepStyle(
        unsungColor = unsungColor,
        sungColor = sungColor,
        glowPalette = glowPalette,
        enableWordLift = true,
        maxLiftPx = with(density) { -3.5.dp.toPx() },
        maxScale = 1.045f,
    )
}

// In each lyric row (attach all visible rows to ONE WeftFrameHub):
Spacer(
    modifier = Modifier
        .size(textLayoutResult.size.toDpSize())
        .weftTextSweep(
            hub = playheadHub,
            textLayoutResult = textLayoutResult,
            segments = rowSegments, // pre-built WeftSweepSegments once per track
            style = sweepStyle,
            extractPlayhead = { _, ints, out ->
                // Read 32-byte WeftPlayheadLayout packed ints
                val posLo = ints.get(0).toLong() and 0xFFFF_FFFFL
                val posHi = ints.get(1).toLong() shl 32
                val flags = ints.get(5)
                val speed = Float.fromBits(ints.get(4))
                out.positionMs = posLo or posHi
                out.playbackRate = if (WeftPlayheadLayout.isPlaying(flags)) speed else 0f
            },
        )
)
```

---

## 6. Power 4: 20 Hz Media Player → 120 Hz Waveforms & Seekbars

### 6.1 Wire `PlaybackService` as Single Producer (`WeftPlayheadChannel`)
Keep one `WeftPlayheadChannel(maxReaders = 4)` in your playback service/controller:

```kotlin
// On ~20 Hz player tick (ExoPlayer / Media3 / desktop audio): 0 B allocated
playheadChannel.publish(
    positionMs = player.currentPosition,
    durationMs = player.duration, // C.TIME_UNSET (< 0) handled safely!
    speed = player.playbackParameters.speed,
    isPlaying = player.isPlaying,
    isBuffering = player.playbackState == Player.STATE_BUFFERING,
)

// On user seek / track change (bumps monotonic seekEpoch for instant backward snaps):
playheadChannel.publishSeek(
    positionMs = targetMs,
    durationMs = player.duration,
    speed = player.playbackParameters.speed,
    isPlaying = player.isPlaying,
)
```

### 6.2 Render at 120 Hz with Zero-Lag PLL (`Modifier.weftPlayheadCanvas`)
Uses a velocity-feedforward Phase-Locked Loop (`0.0 ms` steady-state lag even with `WeftPlayheadConfig.Steady`'s `3000 ms` smoothing window) and automatically emits **0 GPU draws** when paused or buffering-stalled:

```kotlin
val wavePath = remember { Path() }

Canvas(
    modifier = Modifier
        .fillMaxWidth()
        .height(36.dp)
        .weftPlayheadCanvas(
            channel = playheadChannel, // Auto-manages reader pin + AutoPark idle wake!
            config = WeftPlayheadConfig.Sweep,
        ) { positionMs, durationMs, isPlaying ->
            val progress = if (durationMs > 0L) (positionMs.toFloat() / durationMs).coerceIn(0f, 1f) else 0f
            wavePath.rewind()
            // Build wavePath in place and draw...
        }
) {}
```
For sub-millisecond smoothness (`SoundCloudWaveform` / high-DPI scrubbers), use `Modifier.weftPlayheadCanvasExact(reader, config = WeftPlayheadConfig.Steady) { playhead -> ... }`, which exposes `playhead.positionExactMs: Double` and `playhead.progress: Float`.

---

## 7. Consumer Footgun Checklist & Phased Rollout

### Do NOT Do This Inside Hot-Path Blocks (`weftLayer`, `weftShader*`, `weftTextSweep`, `weftCanvasScope`, `weftPlayheadCanvas`)
- **No `SnapshotState` reads or writes** (`mutableStateOf`, `.value`, `collectAsState`) — defeats Weft's Snapshot bypass.
- **No per-frame allocations** — pre-allocate `Path()`, `Paint()`, `WeftSweepSegments`, `WeftGlowPalette`, `WeftBlurCache` with `remember { ... }`; call `path.rewind()` instead of `Path()`.
- **No `Shadow.copy(...)`** inside draw blocks — use `WeftGlowPalette.shadowFor(intensity)`.
- **No `FunctionN` boxing** — use Weft's SAM receivers (`WeftIndexExtractor`, `WeftPlayheadExtractor`, `WeftCanvasScopeDrawer`, `WeftPlayheadDrawer`) instead of wrapping them in generic lambdas.
- **No `Color.argb` (`0xAARRGGBB`)** in `DATA_RAW` `ARGB_8888` pixel buffers — pack little-endian **`0xAABBGGRR`**.

### Recommended Feature-Flag Rollout Order
1. `WeftDiscreteIntEffect` on `LyricsView` / `NowPlayingScreen` (instant win: kills 50 ms `timeline` recomposition storms)
2. `WeftPlayheadChannel` + `Modifier.weftPlayheadCanvas` (`MiniPlayerWavyProgressRing` → `WavySeekBar` → `ProgressRail` → `SoundCloudWaveform`)
3. `Modifier.weftLayer` + `WeftFrameHub` + `WeftBlurCache` (`LiquidGlassTabBar` → `MiniPlayerSwipe` → `AppleMusicLyricsLines`)
4. `WeftBitmapTexture` + `Modifier.weftShaderDraw` / `weftShaderEffect` + `WeftClaimGate` (`FftDataTexture` → `SovereignGpuVisualizer` → `AppleMusicMeshBackdrop` → `LiquidGlass`)
5. `Modifier.weftTextSweep` (`AppleMusicLyricStrip` → `LyricsView`)
