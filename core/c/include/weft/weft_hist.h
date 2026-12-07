// weft_hist.h — Fixed-size 8 KB log-linear nanosecond histogram & monotonic timer
//
// Zero-allocation O(1) recording for on-device latency characterization.
// Buckets [0..255]:   16 ns linear resolution (0 .. 4,095 ns)
// Buckets [256..1023]: log-spaced (~1.5% step) from 4,096 ns up to ~100+ ms.

#ifndef WEFT_HIST_H
#define WEFT_HIST_H

#include <stdint.h>
#include <stddef.h>
#include <string.h>
#include <time.h>

#define WEFT_HIST_LINEAR_BUCKETS 256u
#define WEFT_HIST_LINEAR_STEP_NS 16u
#define WEFT_HIST_LINEAR_MAX_NS  (WEFT_HIST_LINEAR_BUCKETS * WEFT_HIST_LINEAR_STEP_NS) /* 4096 */
#define WEFT_HIST_BUCKETS        1024u

typedef struct {
    uint64_t buckets[WEFT_HIST_BUCKETS];
    uint64_t total_count;
    uint64_t min_ns;
    uint64_t max_ns;
} weft_hist_t;

static inline void weft_hist_init(weft_hist_t* h) {
    if (!h) return;
    memset(h->buckets, 0, sizeof(h->buckets));
    h->total_count = 0;
    h->min_ns = UINT64_MAX;
    h->max_ns = 0;
}

static inline uint32_t weft_hist_bucket_for_ns(uint64_t ns) {
    if (ns < WEFT_HIST_LINEAR_MAX_NS) {
        return (uint32_t)(ns / WEFT_HIST_LINEAR_STEP_NS);
    }
    // Log-linear sub-bucketing above 4096 ns:
    // Find highest set bit k >= 12, then take 5 sub-bits below bit k.
    // Max k supported before clamping: 12 + 23 = 35 (~34 seconds).
    uint32_t msb = 63u - (uint32_t)__builtin_clzll(ns);
    uint32_t group = msb - 12u;
    uint32_t sub = (uint32_t)((ns >> (msb - 5u)) & 31u);
    uint32_t idx = WEFT_HIST_LINEAR_BUCKETS + (group * 32u) + sub;
    if (idx >= WEFT_HIST_BUCKETS) idx = WEFT_HIST_BUCKETS - 1u;
    return idx;
}

static inline uint64_t weft_hist_bucket_upper_ns(uint32_t idx) {
    if (idx < WEFT_HIST_LINEAR_BUCKETS) {
        return ((uint64_t)idx + 1u) * WEFT_HIST_LINEAR_STEP_NS - 1u;
    }
    uint32_t log_idx = idx - WEFT_HIST_LINEAR_BUCKETS;
    uint32_t group = log_idx / 32u;
    uint32_t sub = log_idx % 32u;
    uint32_t msb = group + 12u;
    if (msb >= 63u) return UINT64_MAX;
    uint64_t base = (1ULL << msb);
    uint64_t step = (1ULL << (msb - 5u));
    return base + ((uint64_t)(sub + 1u) * step) - 1u;
}

static inline void weft_hist_record_ns(weft_hist_t* h, uint64_t ns) {
    if (!h) return;
    uint32_t idx = weft_hist_bucket_for_ns(ns);
    h->buckets[idx]++;
    h->total_count++;
    if (ns < h->min_ns) h->min_ns = ns;
    if (ns > h->max_ns) h->max_ns = ns;
}

static inline uint64_t weft_hist_percentile_ns(const weft_hist_t* h, double pct) {
    if (!h || h->total_count == 0) return 0;
    if (pct <= 0.0) return h->min_ns == UINT64_MAX ? 0 : h->min_ns;
    if (pct >= 100.0) return h->max_ns;
    uint64_t target = (uint64_t)((pct / 100.0) * (double)h->total_count);
    if (target == 0) target = 1;
    uint64_t acc = 0;
    for (uint32_t i = 0; i < WEFT_HIST_BUCKETS; ++i) {
        acc += h->buckets[i];
        if (acc >= target) {
            uint64_t upper = weft_hist_bucket_upper_ns(i);
            return (upper > h->max_ns) ? h->max_ns : upper;
        }
    }
    return h->max_ns;
}

static inline uint64_t weft_mono_ns(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000000000ULL + (uint64_t)ts.tv_nsec;
}

#if defined(__aarch64__)
static inline uint64_t weft_read_cntvct(void) {
    uint64_t v;
    __asm__ volatile("isb; mrs %0, cntvct_el0" : "=r"(v) :: "memory");
    return v;
}

static inline uint64_t weft_cntfrq_hz(void) {
    uint64_t f;
    __asm__ volatile("mrs %0, cntfrq_el0" : "=r"(f));
    return f ? f : 19200000ULL;
}

static inline uint64_t weft_ticks_to_ns(uint64_t ticks, uint64_t freq_hz) {
    if (freq_hz == 0) return 0;
    // Use 128-bit multiply to avoid overflow over long durations
    __uint128_t num = (__uint128_t)ticks * 1000000000ULL;
    return (uint64_t)(num / freq_hz);
}
#else
static inline uint64_t weft_read_cntvct(void) {
    return weft_mono_ns();
}

static inline uint64_t weft_cntfrq_hz(void) {
    return 1000000000ULL;
}

static inline uint64_t weft_ticks_to_ns(uint64_t ticks, uint64_t freq_hz) {
    (void)freq_hz;
    return ticks;
}
#endif

#endif /* WEFT_HIST_H */
