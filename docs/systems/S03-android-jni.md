# S03 — Android JNI Bridge

## Purpose
Exposes `core/c/weft.c`, `core/c/fanout.c`, and `core/c/fanout_simd.c` to Android/JVM Kotlin via `android/weft-core/`.

## Sources
- Native bridge: `android/weft-core/src/main/cpp/weft_jni.c` and `android/weft-core/src/main/cpp/CMakeLists.txt` (builds `libweft_core.so` for `arm64-v8a`, `armeabi-v7a`, `x86_64`).
- Kotlin API: `android/weft-core/src/main/kotlin/dev/weft/` (`TriadNative.kt`, `Weft.kt`, `Fanout.kt`, `FanoutCompat.kt`, `FanoutVhBridge.java`, `Steward.kt`, `FrameCursor.kt`, `Heddle.kt`).

## Boundary Rules
- Direct buffers (`DirectByteBuffer`) are allocated once at setup; hot-path `publish`/`claim` calls exchange primitive handles/indices with zero per-frame heap allocation (`rLiveBuf(0)` reuses the pre-allocated `DirectByteBuffer`).
- `Steward` and `Weft` automatically bind to `TriadNative` when `libweft_core.so` is loaded (falling back to JVM heap buffers only when native library loading is unavailable).
- `weft_jni.c` tracks `steward_native_t` ownership on each `weft_jni_node_t` so `weftRelease()` before `stewardDestroy()` unregisters safely without double-free.
- `TriadNative.kt` (`39` external functions) and `weft_jni.c` (`39` `JNIEXPORT` symbols) must remain 1:1.
- `TriadNativeJniTest` (`android/weft-core/src/test/kotlin/dev/weft/TriadNativeJniTest.kt`) exercises `libweft_core.so` directly on the host JVM in CI (`WEFT_REQUIRE_JNI=true`), including concurrent producer/consumer and I6 reclaim roundtrips.
