# Weft

A minimal, wait-free C11 triple-buffer kernel (**Triad Protocol**) with Android JNI and Jetpack Compose bindings for zero-allocation, lock-free high-frequency UI state.

## Architecture

- **1 Writer, 1 Reader, 3 Buffers, 1 Atomic (`latest`):** Wait-free `O(1)` `publish()` and `claim()` via `atomic_exchange` (`memory_order_acq_rel`). No locks, no CAS retry loops, no per-frame allocations.
- **Latest-Wins Semantics:** Intermediate frames may be dropped silently; the reader always claims the freshest complete buffer without blocking the writer.
- **Fan-out Ring & SIMD Claim Copy:** `fanout.{h,c}` + `fanout_simd.{h,c}` (NEON on `aarch64`, scalar fallback elsewhere) for multi-slot/batch UI state streams.

## Repository Layout

```text
core/c/      # C11 kernel (weft.{h,c}, fanout.{h,c}, fanout_simd.{h,c}, frame_cursor.{h,c}) + litmus/unit tests
android/     # Android NDK/JNI bridge (weft-core), Compose adapter (weft-compose), BOM, sample-app
```

## Build & Test

```sh
# Build and run C11 unit + litmus tests (L1-L16)
make test

# Run with AddressSanitizer + UndefinedBehaviorSanitizer
make test-asan

# Run with ThreadSanitizer
make test-tsan
```

### Android

```sh
cd android
./gradlew test assembleRelease
```
