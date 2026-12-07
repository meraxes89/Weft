# S03 — Android JNI Bridge

## Purpose
Exposes `core/c/weft.c`, `core/c/fanout.c`, and `core/c/fanout_simd.c` to Android/JVM Kotlin via `android/weft-core/`.

## Sources
- Native bridge: `android/weft-core/src/main/cpp/weft_jni.c` and `android/weft-core/src/main/cpp/CMakeLists.txt` (builds `libweft_core.so` for `arm64-v8a`, `armeabi-v7a`, `x86_64`).
- Kotlin API: `android/weft-core/src/main/kotlin/dev/weft/` (`TriadNative.kt`, `Weft.kt`, `Fanout.kt`, `Steward.kt`, `FrameCursor.kt`, `Governor.kt`, `Recycler.kt`).

## Boundary Rules
- Direct buffers (`DirectByteBuffer`) are allocated once at setup; hot-path `publish`/`claim` calls exchange primitive handles/indices with zero per-frame heap allocation.
- Any JNI signature change in `TriadNative.kt` must be updated in `weft_jni.c` in the same PR.
