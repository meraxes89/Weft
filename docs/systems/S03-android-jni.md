# S03 — Android JNI Bridge

## Purpose
Exposes `core/c/src/triad/weft.c`, `core/c/src/fanout/fanout.c`, `core/c/src/fanout/fanout_hp.c`, `core/c/src/fanout/fanout_simd.c`, and `core/c/include/weft/weft_hist.h` to Android/JVM Kotlin via `android/weft-core/`.

## Sources
- Native bridge: `android/weft-core/src/main/cpp/weft_jni.c`, `weft_alloc_audit.c`, and `CMakeLists.txt` (builds `libweft_core.so` with `-moutline-atomics` on `arm64-v8a` and `libweft_alloc_audit.so`).
- Kotlin API: `android/weft-core/src/main/kotlin/dev/weft/` (`TriadNative.kt`, `CriticalNativeBridge.kt`, `WeftSlotChannel.kt`, `Weft.kt`, `Fanout.kt`, `FanoutCompat.kt`, `FanoutVhBridge.java`, `Steward.kt`, `FrameCursor.kt`, `Heddle.kt`).

## Boundary Rules
- Direct buffers (`DirectByteBuffer`) are allocated once at setup; hot-path `wBegin()`, `publish()`, `claim()`, and pre-mapped `WeftTriadSlotChannel` / `WeftHazardFanout` views reuse pre-allocated `DirectByteBuffer`s with zero per-frame heap allocation.
- On Android 14+ (API 34+), `WeftSlotChannel` routes primitive hot-path transitions through `CriticalNativeBridge` (`@CriticalNative`, registered via `RegisterNatives` in `JNI_OnLoad`), falling back to standard JNI on API 24–33. `GetPrimitiveArrayCritical` is banned.
- `Steward`, `Weft`, `WeftFanoutBroadcaster`, and `WeftFanoutReader` automatically bind to `TriadNative` when `libweft_core.so` is loaded (falling back to JVM heap/VarHandle buffers only when native library loading is unavailable).
- `weft_jni.c` tracks `steward_native_t` ownership on each `weft_jni_node_t` so `weftRelease()` before `stewardDestroy()` unregisters safely without double-free.
- `TriadNative.kt` (`40` external functions) and `weft_jni.c` (`40` `JNIEXPORT` symbols) must remain 1:1.
- `TriadNativeJniTest` (`android/weft-core/src/test/kotlin/dev/weft/TriadNativeJniTest.kt`) exercises `libweft_core.so` directly on the host JVM in CI (`WEFT_REQUIRE_JNI=true`), including concurrent producer/consumer and I6 reclaim roundtrips.
