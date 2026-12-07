# ADR-0002: Wait-Free Hazard-Pin Fanout, 128 B Alignment, and `@CriticalNative` JNI

- **Status:** Accepted
- **Date:** 2026-12-07

## Context
Experiment 001 on Vivo V2336 (Snapdragon 4 Gen 2, ARMv8.2-A big.LITTLE, 120 Hz AMOLED, Android 16) revealed three critical-path bottlenecks preventing `p99 <= 8.33 ms` and sub-100/200/250 ns kernel/JNI transitions:
1. Per-element `DirectByteBuffer.putInt()` loops and multi-crossing regular JNI calls (~60–100 ns per crossing) on 16–64 KB frames.
2. Shared cache-line bouncing across Cortex-A78/A55 cores (`64 B` L1 lines paired into `128 B` L2 spatial-prefetch blocks) and ARMv8.0 LL/SC atomics (`ldaxr`/`stlxr`).
3. Compose `MutableLongState` + `withFrameNanos` + 96 `Box`/`graphicsLayer` nodes driving 96 RenderNode updates per vsync.

## Decision
1. **Wait-Free Per-Reader Hazard-Pin Fanout (`core/c/fanout_hp.{h,c}`):**
   - Introduce an 8-slot, up-to-6-reader pre-faulted `mmap` ring where each reader owns an `alignas(128)` `pinned_slot` hazard pointer.
   - The writer publishes `pub_slot` (`memory_order_release`), executes a Dekker `memory_order_seq_cst` fence, scans the 6 reader pins (`memory_order_acquire`), and picks a guaranteed-unpinned slot via `__builtin_ctz` (`RBIT/CLZ` on ARM64).
   - Readers perform zero payload copies on `claim()` and zero reader-reader cache-line bouncing.
   - `core/c/fanout.{h,c}` (RFC 0004 seqlock layout) remains intact for cross-language byte-compatibility.
2. **`128 B` Cache-Line Isolation & `-moutline-atomics`:**
   - Align independently mutated atomics (`latest`, `w_work`, `r_work` in `weft.h`; `pub_slot`, `cur_write_slot`, `readers[r]` in `fanout_hp.h`) to `alignas(128)`.
   - Compile `arm64-v8a` native targets with `-moutline-atomics` for runtime LSE instruction dispatch (`swpal`/`ldaddal`).
3. **Pre-Mapped Slot Buffers & `@CriticalNative` Boundary (`CriticalNativeBridge.kt`, `weft_jni.c`):**
   - Cache per-slot `DirectByteBuffer` (`ByteOrder.nativeOrder().asIntBuffer()` / `.asFloatBuffer()`) once at initialization; hot-path transitions pass only primitive handles/slots/timestamps via `@CriticalNative` (`RegisterNatives`) on API 34+, with standard JNI fallback for API 24–33 (`minSdk = 24`).
   - Ban `GetPrimitiveArrayCritical` to prevent GC checkpoint stalls under `gc_noise=true`.
4. **Zero-Snapshot `WeftCanvasNode` (`weft-compose`):**
   - Drive draw-only invalidation via `Modifier.Node` + `DrawModifierNode` + `Choreographer.FrameCallback` (`invalidateDraw()`) with zero Compose Snapshot reads/writes.

## Consequences
- Preserves `minSdk = 24` compatibility while unlocking `@CriticalNative` zero-safepoint transitions on Android 14+ (API 34+).
- `WeftHazardFanout` trades RFC 0004's unbounded reader count for a fixed `<= 6` reader cap in exchange for wait-free writer slot selection and zero-copy, zero-contention reads.
- `WeftNativeSys` and `WeftNativeHist` provide zero-alloc on-device nanosecond histograms (`cntvct_el0`) and `CLOCK_MONOTONIC` producer→latch freshness tracking.
