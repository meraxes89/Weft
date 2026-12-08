---
name: weft-shaders
description: >-
  Wire AGSL/SkSL GPU shaders (Modifier.weftShaderDraw vs Modifier.weftShaderEffect),
  zero-copy FFT WeftBitmapTexture (0xAABBGGRR little-endian contract), and
  WeftClaimGate backdrop FBO pacing. Use when migrating RuntimeShader,
  Agsl33Isolated, GPU visualizers, Liquid Glass, or layerBackdrop captures.
---

# Weft Shaders: Dual-Mode AGSL/SkSL, Raw FFT Textures & FBO Pacing

Load `weft` for Gradle setup and global invariants. Because `android.graphics.RenderEffect.createRuntimeShaderEffect()` snapshots `RuntimeShader` uniforms immutably, Weft splits shaders into two distinct modifiers and never exposes Android API 31/33 types in public signatures (safe down to API 26).

## 1. Choose Direct Draw vs Subtree RenderEffect

| Mode | Use Case | Hot-Path Allocation | Fallback on Older Android |
|---|---|---|---|
| `Modifier.weftShaderDraw` | Procedural surface (FFT visualizer, mesh backdrop, glow); replaces node drawing | **Strictly `0 B/frame`** at 120 Hz (mutates 1 pre-allocated `Paint`) | API < 33 calls `onFallbackDraw(canvas, floats, ints, wPx, hPx)` |
| `Modifier.weftShaderEffect` | Wraps child subtree into `uniform shader content;` (`LiquidGlass`, refraction, blur) | `0` rebuilds/invalidations on idle or within `uniformEpsilon`; ~48 B only when dirty | API 31–32 runs `onBlurFallback { blurRadiusPx = ... }`; API 26–30 safe no-op |

- Pass `enabled = ...` to pause GPU work when off-screen/inactive (`weftShader*` uses `enabled` gating; it has no `idlePolicy` parameter).
- `skslSource` defaults to `agslSource`. Supply explicit `skslSource` only if Skiko (JVM/iOS/WasmJS) syntax diverges from Android AGSL.

## 2. Wire `WeftBitmapTexture` (CRITICAL: `0xAABBGGRR` + `uploadSlot`)

1. Allocate **outside** frame blocks and dispose in `DisposableEffect`:
```kotlin
val fftTex = remember {
    WeftBitmapTexture(
        width = 1024,
        height = 1,
        format = WeftTextureFormat.ARGB_8888,
        colorMode = WeftTextureColorMode.DATA_RAW, // LINEAR_SRGB + unpremul on Android & Skiko
    )
}
DisposableEffect(fftTex) { onDispose { fftTex.close() } }
```
2. **Pack raw ints as little-endian `0xAABBGGRR`, NEVER `Color.argb` (`0xAARRGGBB`):** Both Android `ARGB_8888` (`copyPixelsFromBuffer`) and Skiko `RGBA_8888` read bytes in `[R, G, B, A]` order:
```kotlin
val packed = ((a and 0xFF) shl 24) or ((b and 0xFF) shl 16) or ((g and 0xFF) shl 8) or (r and 0xFF)
```
3. **Upload inside `onUniforms` using `uploadSlot(...)` (NEVER `uploadIfNew(reader)`):** The shader modifier already claimed `slotIndex` for this frame; calling `uploadIfNew` consumes or collides with the reader.
4. Bind `DATA_RAW` (FFT, LUTs) via `setInputBuffer(...)` (bypasses gamma/premul), and `COLOR_SRGB` artwork via `setInputShader(...)`:
```kotlin
Spacer(
    modifier = Modifier
        .fillMaxSize()
        .weftShaderDraw(
            reader = fftReader,
            agslSource = VISUALIZER_AGSL,
            onFallbackDraw = { canvas, floats, ints, wPx, hPx -> /* 2D Canvas API < 33 */ },
        ) {
            fftTex.uploadSlot(
                epoch = prodTimestampNs,
                buf = fftReader.byteView(slotIndex),
                byteOffset = 16,
            )
            setFloat("uResolution", widthPx, heightPx)
            setFloat("uBass", floatAt(0))
            setInputBuffer("uFftData", fftTex)
        }
)
```

## 3. Wire Subtree Effect (`Modifier.weftShaderEffect`)

```kotlin
Box(
    modifier = Modifier.weftShaderEffect(
        reader = glassReader,
        agslSource = LIQUID_GLASS_AGSL, // declares `uniform shader content;`
        inputShaderName = "content",
        uniformEpsilon = 1e-4f,
        onBlurFallback = { blurRadiusPx = floatAt(2) }, // quantized 0.5 px hardware blur on API 31-32
    ) {
        setFloat("uPress", floatAt(0), floatAt(1))
        setFloat("uRefraction", floatAt(2))
    }
) { /* glass subtree */ }
```

## 4. Gate Heavy Backdrop FBO Captures (`WeftClaimGate`)

Never call `backdropLayer.record { drawContent() }` blindly at 120 Hz on mid-tier GPUs:
1. Remember one `WeftClaimGate`:
```kotlin
val backdropGate = remember {
    WeftClaimGate(
        minIntervalNanos = 16_666_667L, // 60 Hz cap (includes 0.5 ms phase-jitter slack)
        cadenceDivisor = 2,             // every 2nd upstream claim
        frameBudgetNanos = 6_000_000L,  // 3 frames > 80% budget steps 2x -> 4x (30 Hz)
    )
}
```
2. Call `if (backdropGate.shouldRecord(claimCounter, frameTimeNanos))` -> `backdropLayer.record { ... }` -> `backdropGate.markRecorded(claimCounter, frameTimeNanos)`.
3. **`claimCounter` must increment by `+1` per upstream slot claim** (never pass raw nanosecond timestamps — `cadenceDivisor` and adaptive `2x -> 4x` backoff check `epochDelta >= adaptiveDivisor`). Use a `WeftClaimSource` (`WeftShader*Node` / `BaseWeftDrawNode`) directly, or increment a plain `var claimCounter = 0L` in a tiny `WeftHubSubscriber` when driving from `WeftFrameHub`.
4. Call `backdropGate.invalidate()` on track artwork, theme, or bounds changes, and optionally feed `FrameMetrics` durations into `backdropGate.reportFrameDurationNanos(ns)`.
