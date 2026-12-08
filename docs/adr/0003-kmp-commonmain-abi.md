# ADR-0003: Lock `dev.weft:weft-*` KMP `commonMain` ABI, Target Matrix, and Zero-Alloc Buffer Views

- **Status:** Accepted
- **Date:** 2026-12-08
- **Supersedes:** Android-only Maven coordinates (`com.android.library` direct `release` publication)

## Context
Compose Multiplatform consumers such as Streamify place shared UI hot paths (`MiniPlayerSwipe`, `LyricsView`, `NowPlayingScreen`, `LiquidGlass`, `WavySeekBar`) in `commonMain` across 5 targets (`android`, `jvm`, `iosArm64`, `iosSimulatorArm64`, `wasmJs`). Publishing Android-only AARs forces downstream consumers to maintain `expect`/`actual` shims around every Weft API.

## Decision
1. **Coordinates & Versioning:** Publish `dev.weft:weft-bom`, `dev.weft:weft-core`, and `dev.weft:weft-compose` starting at `0.3.0` as Gradle Module Metadata KMP roots covering `android`, `jvm`, `iosArm64`, `iosSimulatorArm64`, and `wasmJs`.
2. **Zero-Alloc `commonMain` Buffer ABI:** Lock `expect class WeftFloatView`, `WeftIntView`, and `WeftByteView` to `java.nio.*Buffer`-compatible method signatures so Android and Desktop JVM compile via `actual typealias` with zero wrapper allocation.
3. **Target Backends:** Android preserves C11/JNI (`@CriticalNative` on API 34+) and `Choreographer`; Desktop JVM uses a pure-JVM `DirectByteBuffer` 8-slot ring; `iosMain` and `wasmJsMain` use pre-allocated `ByteArray`-backed 8-slot views; non-Android Compose targets share `skikoMain` (`withFrameNanos`, Skia `RuntimeEffect`, and Skia `Bitmap`/`Image`/`Shader`).
4. **Atomic Publishing:** Release publications run on a single `macos-14` runner so all 5 target variants are written into root `.module` metadata atomically without cross-OS overwrite corruption, verified by `scripts/verify_maven_metadata.py`.

## Consequences
- Zero regression to Android C11/JNI kernel latency or `0 B/frame` UI hot paths.
- Existing Android-only Gradle consumers upgrade seamlessly via Gradle Module Metadata (`dev.weft:weft-core` -> `-android.aar`).
- `WeftHeddle` (`ViewModel`) and raw `Modifier.weftCanvas` remain in `androidMain`; `AutoCloseable` `WeftSlotChannel` / `WeftPlayheadChannel` + `rememberWeftSlotChannel` / `rememberWeftPlayheadChannel` are the canonical `commonMain` APIs.
