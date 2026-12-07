# ADR-0001: C11 Kernel and Minimal JNI Boundary

- **Status:** Accepted
- **Date:** 2026-12-07

## Context
Weft accumulated multiple language ports (Rust, TypeScript, Dart, Python, Swift, WASM) and unrelated prototypes (cluster mesh, tensor fabric, schema compiler, marketing website) that diluted the core Triad Protocol primitive needed by `streamify-apk`. Additionally, we evaluated using Mozilla UniFFI instead of hand-written JNI for Android/Kotlin bindings.

## Decision
1. **C11 as the sole kernel language:** `core/c/` (`weft.{h,c}`, `fanout.{h,c}`, `fanout_simd.{h,c}`, `frame_cursor.{h,c}`) is the single source of truth for the native protocol.
2. **Scoped to Android/Compose:** Keep `android/` (`weft-core`, `weft-compose`, `weft-bom`, `sample-app`) and remove unrelated language ports and non-channel prototypes.
3. **Minimal JNI over UniFFI:** Use `android/weft-core/src/main/cpp/weft_jni.c` with `DirectByteBuffer` setup once at initialization and primitive handle/index exchanges on the hot path. Do not wrap C11 in Rust + UniFFI + JNA, as UniFFI targets coarse-grained Rust APIs and JNA/buffer marshalling violates the zero-allocation hot-path contract.

## Consequences
- Native build requires only C11 + Android NDK/CMake (no Rust/Cargo/JNA toolchain).
- If iOS KMP is added later, Kotlin/Native `cinterop` can bind directly to `core/c/weft.h` without changing this kernel boundary.
