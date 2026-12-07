# S02 — Fan-out Ring & SIMD Claim Copy

## Purpose
Multi-slot ring buffer (`core/c/fanout.h`, `core/c/fanout.c`), frame-drop accounting cursor (`core/c/frame_cursor.h`, `core/c/frame_cursor.c`), and runtime-dispatched SIMD payload copy (`core/c/fanout_simd.h`, `core/c/fanout_simd.c`).

## Behaviour
- **Fan-out ring:** Allows multiple independent readers to attach to a single producer's ring without back-pressure, using stamp bracketing to reject torn slots.
- **SIMD claim copy:** Dispatches to ARM NEON on `aarch64` or scalar fallback elsewhere, with `-DWEFT_FANOUT_SIMD_DISABLE=1` escape hatch.
- **Frame cursor:** Tracks `fresh`, `dropped`, and reset conditions across consecutive `claim()` calls without modifying protocol state.

## Verification
`core/c/fanout_test.c` (`F1`–`F9`, `FC1`–`FC6`) and `core/c/fanout_simd_test.c` (`FS1`–`FS5`).
