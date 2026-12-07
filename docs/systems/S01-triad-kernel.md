# S01 — Triad Protocol Kernel

## Purpose
Single-writer, single-reader wait-free triple-buffer channel in C11 (`core/c/include/weft/weft.h`, `core/c/src/triad/weft.c`).

## Invariants & Memory Model
- **Three buffers, one atomic (`latest`):** Writer holds `w_work`, reader holds `r_work`, shared atomic `latest` holds the third slot index. `latest`, `w_work`, `r_work`, `revoked`, and telemetry counters are isolated on `alignas(128)` boundaries for ARM64 L2 spatial-prefetch pairs, with per-slot `prod_ts_ns[3]` for zero-copy freshness tracking.
- **No locks, no CAS loops, no `memory_order_seq_cst`:** `publish` and `claim` perform a single `atomic_exchange` with `memory_order_acq_rel`.
- **Buffer layout:** `[0..16)` envelope (`magic = 0x54464557`, `version = 1`, `header_size`, `seq`, `payload_len`), `[16..16+payload_max)` payload, `[buf_size-8..buf_size)` `seq` canary, 64-byte aligned.
- **Input validation:** `payload_max` must be in `[1, WEFT_PAYLOAD_MAX_LIMIT]` (`1 MiB`).
- **Bounded revocation:** `weft_revoke()` + `weft_reclaim()` uses `revoked` (`Release`/`Relaxed`) and `epoch` (`AcqRel`/`Acquire`) so memory is only freed after writer ACK or fails with `WEFT_RECLAIM_TIMEOUT`.

## Verification
- `core/c/tests/litmus_runner.c` runs `L1-tear` through `L16-rapid-reclaim` under `-std=c11 -Wall -Wextra -Werror`, ASan+UBSan, and TSan (in CI).
- `core/c/bench/weft_bench.c` (`make bench`) measures `weft_publish()` and `weft_r_claim()` p50/p99/p99.9 latency and throughput.
