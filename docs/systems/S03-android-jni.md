# S03 — Android JNI Bridge

## Purpose
Exposes `core/c/weft.c`, `core/c/fanout.c`, and `core/c/fanout_simd.c` to Android/JVM Kotlin via `android/weft-core/`.

## Sources
- Native bridge: `android/weft-core/src/main/cpp/weft_jni.c` and `android/weft-core/src/main/cpp/CMakeLists.txt` (builds `libweft_core.so` for `arm64-v8a`, `armeabi-v7a`, `x86_64`).
- Kotlin API: `android/weft-core/src/main/kotlin/dev/weft/` (`TriadNative.kt`, `Weft.kt`, `Fanout.kt`, `FanoutCompat.kt`, `FanoutVhBridge.java`, `Steward.kt`, `FrameCursor.kt`, `Heddle.kt`).

## Boundary Rules
- Direct buffers (`DirectByteBuffer`) are allocated once at setup; hot-path `wBegin()`, `publish()`, and `claim()`/`rLiveBuf(0)` reuse pre-allocated `DirectByteBuffer`s with zero per-frame heap allocation.
- `Steward`, `Weft`, `WeftFanoutBroadcaster`, and `WeftFanoutReader` automatically bind to `TriadNative` when `libweft_core.so` is loaded (falling back to JVM heap/VarHandle buffers only when native library loading is unavailable).
- `weft_jni.c` tracks `steward_native_t` ownership on each `weft_jni_node_t` so `weftRelease()` before `stewardDestroy()` unregisters safely without double-free.
- `TriadNative.kt` (`40` external functions) and `weft_jni.c` (`40` `JNIEXPORT` symbols) must remain 1:1.
- `TriadNativeJniTest` (`android/weft-core/src/test/kotlin/dev/weft/TriadNativeJniTest.kt`) exercises `libweft_core.so` directly on the host JVM in CI (`WEFT_REQUIRE_JNI=true`), including concurrent producer/consumer and I6 reclaim roundtrips.
