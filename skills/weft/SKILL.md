---
name: weft
description: >-
  Core architecture, mental model, Gradle KMP setup, primitive router, and audit
  checklist for wiring dev.weft:weft-* (0.3.0+) into any Android or Compose
  Multiplatform repository. Use whenever integrating Weft, choosing between
  WeftPlayheadChannel, WeftSlotChannel, Modifier.weftLayer, Modifier.weftTextSweep,
  Modifier.weftShaderDraw, Modifier.weftShaderEffect, or reviewing Weft hot paths.
---

# Weft Integration Mental Model & Router

Compose composition and layout run **once** on mount. Producers write primitives into a lock-free 8-slot ring (`WeftSlotChannel` / `WeftPlayheadChannel`, max **6** concurrent readers, `@CriticalNative` C11 `libweft_core.so` on Android). UI nodes claim slots on VSYNC (`Choreographer` / `withFrameNanos`) and mutate `GraphicsLayer` (`RenderNode`), `Paint`, `DrawScope`, or shaders directly — **0 SnapshotState reads, 0 recompositions, 0 layouts, 0 B/frame**.

## 1. Pick the Right Skill & Primitive

| Workload | Primary Weft APIs | Load Companion Skill |
|---|---|---|
| Gradle/KMP setup & audit | `dev.weft:weft-bom:0.3.0`, `weft-core`, `weft-compose` | *(this skill)* |
| Transforms, alpha, blur, `LazyColumn` rows, custom vector `DrawScope` | `WeftSlotChannel`, `Modifier.weftLayer`, `rememberWeftFrameHub`, `WeftBlurCache`, `WeftIdlePolicy.AutoPark`, `Modifier.weftCanvasScope` | `weft-compose` |
| 20 Hz audio/video player -> 120 Hz seekbar, progress ring, waveform | `WeftPlayheadChannel`, `Modifier.weftPlayheadCanvas`, `Modifier.weftPlayheadCanvasExact`, `WeftPlayheadConfig` | `weft-playhead` |
| Synced / karaoke lyrics, active-line index jumps without 50 ms recompositions | `WeftTimestampIndex`, `WeftDiscreteIntEffect`, `rememberWeftDiscreteInt`, `Modifier.weftTextSweep`, `WeftGlowPalette` | `weft-lyrics` |
| AGSL/SkSL shaders, FFT data textures, Liquid Glass, backdrop FBO pacing | `Modifier.weftShaderDraw`, `Modifier.weftShaderEffect`, `WeftBitmapTexture`, `WeftClaimGate` | `weft-shaders` |

## 2. Wire Gradle Dependencies (`0.3.0+`)

Weft publishes unified Gradle Module Metadata across 5 targets (`android`, `jvm`, `iosArm64`, `iosSimulatorArm64`, `wasmJs`). Android-only and KMP modules resolve from the same coordinates (`minSdk = 24`, ABIs `arm64-v8a`, `armeabi-v7a`, `x86_64`, `JVM_17`).

1. Add GitHub Packages in `settings.gradle.kts`:
```kotlin
maven {
    name = "GitHubPackages"
    url = uri("https://maven.pkg.github.com/meraxes89/Weft")
    credentials {
        username = System.getenv("GITHUB_ACTOR") ?: providers.gradleProperty("gpr.user").orNull
        password = System.getenv("GITHUB_TOKEN") ?: providers.gradleProperty("gpr.key").orNull
    }
}
```
2. Add BOM + artifacts in `commonMain.dependencies` (or Android `dependencies {}`):
```kotlin
implementation(project.dependencies.platform("dev.weft:weft-bom:0.3.0"))
implementation("dev.weft:weft-core")
implementation("dev.weft:weft-compose")
```
3. Never use `WeftHeddle` or `Modifier.weftCanvas` in `commonMain` (they are `androidMain`-only). Never use deprecated `Modifier.weftGraphicsLayer` (replace with `Modifier.weftLayer`).

## 3. The 7 Non-Negotiable Wiring Laws (Pre-Flight Audit)

1. **Respect the 6-reader ceiling & 1-consumer-per-reader rule:** `WeftSlotChannel` / `WeftPlayheadChannel` allows `maxReaders <= 6`. One raw `WeftSlotReader` throws `IllegalStateException` if attached to 2+ standalone nodes. Fan out to 2+ composables or `LazyColumn` items via **1** `rememberWeftFrameHub(reader)`.
2. **Release every owned resource:** Use `rememberWeftSlotChannel` / `rememberWeftPlayheadChannel` / `Modifier.weftPlayheadCanvas(channel)` in UI scope, OR close service-owned channels on teardown and wrap every manual `channel.createReader()` / `WeftBitmapTexture` in `DisposableEffect { onDispose { close() } }`.
3. **Never touch Compose Snapshot state on the frame path:** Zero `mutableStateOf`, `.value`, or `collectAsState` reads/writes inside `weftLayer`, `weftShader*`, `weftTextSweep`, `weftCanvasScope`, `weftPlayheadCanvas*`, or `WeftIndexExtractor`.
4. **Zero heap allocations & unboxed SAM receivers:** Pre-allocate `Path()`, `Paint()`, `Stroke()`, `WeftBlurCache`, `WeftSweepSegments`, and `WeftGlowPalette` inside `remember { ... }`; call `path.rewind()`. Never wrap Weft SAM interfaces in generic `FunctionN` lambdas with primitives.
5. **Indexed buffer access only:** Read/write `WeftFloatView` / `WeftIntView` / `WeftByteView` exclusively with `floatAt(i)`, `intAt(i)`, `get(i)`, `put(i, v)`, or `view[i] = v`. Never call `.position()`, `.limit()`, or `.slice()`.
6. **Protect 120 Hz LTPO battery life:** Gate bounded gestures with `enabled = isDragging || isSettling`, or pass `WeftIdlePolicy.AutoPark(idleFrames = 12, wakeChannel = ...)` and call `wakeChannel.wakeIfParked()` after `publishAndNext()`.
7. **Pack raw GPU textures little-endian:** For `WeftTextureFormat.ARGB_8888` + `DATA_RAW`, pack `(a shl 24) or (b shl 16) or (g shl 8) or r` (`0xAABBGGRR`), never `Color.argb` (`0xAARRGGBB`).
