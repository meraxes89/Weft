# S02 — Fan-out Ring & SIMD Claim Copy

## Purpose
Multi-slot ring buffers (`core/c/include/weft/fanout.h`, `core/c/src/fanout/fanout.c` RFC 0004 seqlock ring and `core/c/include/weft/fanout_hp.h`, `core/c/src/fanout/fanout_hp.c` wait-free per-reader hazard-pin ring), frame-drop accounting cursor (`core/c/include/weft/frame_cursor.h`, `core/c/src/fanout/frame_cursor.c`), and runtime-dispatched SIMD payload copy (`core/c/include/weft/fanout_simd.h`, `core/c/src/fanout/fanout_simd.c`).

## Behaviour
- **RFC 0004 Fan-out ring (`fanout.{h,c}`):** Allows multiple independent readers to attach to a single producer's ring without back-pressure, using stamp bracketing to reject torn slots.
- **Wait-Free Hazard-Pin Fan-out (`fanout_hp.{h,c}`, ADR-0002):** 8 pre-faulted `mmap` slots supporting up to 6 concurrent zero-copy readers; each reader owns an `alignas(128)` `pinned_slot` hazard pointer with Dekker `seq_cst` fencing and `__builtin_ctz` (`RBIT/CLZ`) free-slot selection.
- **SIMD claim copy:** Dispatches to ARM NEON on `aarch64` or scalar fallback elsewhere, with `-DWEFT_FANOUT_SIMD_DISABLE=1` escape hatch.
- **Frame cursor:** Tracks `fresh`, `dropped`, and reset conditions across consecutive `claim()` calls without modifying protocol state.

## Verification
`core/c/tests/fanout_test.c` (`F1`–`F9`, `FC1`–`FC6`), `core/c/tests/fanout_hp_test.c` (6-reader contention, 0 torn reads, `128 B` layout assertions), and `core/c/tests/fanout_simd_test.c` (`FS1`–`FS5`).
