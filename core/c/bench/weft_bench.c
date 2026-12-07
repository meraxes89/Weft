// weft_bench.c — Focused latency & throughput benchmark for the C11 Triad kernel.
//
// Measures p50 / p99 / p99.9 latency (ns) and throughput (ops/s) for:
//   1. Uncontended weft_publish()
//   2. Uncontended weft_r_claim()
//   3. Concurrent 2-thread SPSC publish + claim (512-byte payload)

#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif

#include "weft/weft.h"

#include <pthread.h>
#include <stdatomic.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

enum {
    BENCH_WARMUP = 20000,
    BENCH_ITERS  = 200000,
    BENCH_PAYLOAD = 512,
};

static inline uint64_t now_ns(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000000000ull + (uint64_t)ts.tv_nsec;
}

static int cmp_u64(const void* a, const void* b) {
    uint64_t va = *(const uint64_t*)a;
    uint64_t vb = *(const uint64_t*)b;
    return (va > vb) - (va < vb);
}

static void report_latencies(const char* label, uint64_t* samples, size_t n, uint64_t total_ns) {
    qsort(samples, n, sizeof(uint64_t), cmp_u64);
    uint64_t p50  = samples[(n * 50) / 100];
    uint64_t p99  = samples[(n * 99) / 100];
    uint64_t p999 = samples[(n * 999) / 1000];
    double ops_s = total_ns > 0 ? ((double)n * 1e9) / (double)total_ns : 0.0;
    printf("%-32s n=%zu  p50=%4llu ns  p99=%4llu ns  p99.9=%5llu ns  throughput=%.2f Mops/s\n",
           label, n,
           (unsigned long long)p50,
           (unsigned long long)p99,
           (unsigned long long)p999,
           ops_s / 1e6);
}

typedef struct {
    weft_t* w;
    atomic_bool stop;
    uint64_t publishes;
} writer_ctx_t;

static void* spsc_writer(void* arg) {
    writer_ctx_t* ctx = (writer_ctx_t*)arg;
    uint32_t seq = 1;
    while (!atomic_load_explicit(&ctx->stop, memory_order_relaxed)) {
        uint8_t* p = weft_w_begin(ctx->w);
        p[0] = (uint8_t)(seq & 0xFF);
        if (weft_publish(ctx->w, seq, BENCH_PAYLOAD) == WEFT_PUB_OK) {
            ctx->publishes++;
            seq++;
        }
    }
    return NULL;
}

int main(void) {
    weft_t w;
    if (weft_init(&w, BENCH_PAYLOAD) != 0) {
        fprintf(stderr, "weft_init failed\n");
        return 1;
    }

    uint64_t* samples = (uint64_t*)malloc(BENCH_ITERS * sizeof(uint64_t));
    if (!samples) {
        weft_destroy(&w);
        return 1;
    }

    // 1. Uncontended publish
    for (size_t i = 0; i < BENCH_WARMUP; i++) {
        uint8_t* p = weft_w_begin(&w);
        p[0] = (uint8_t)i;
        weft_publish(&w, (uint32_t)(i + 1), BENCH_PAYLOAD);
    }
    uint64_t t_start = now_ns();
    for (size_t i = 0; i < BENCH_ITERS; i++) {
        uint64_t t0 = now_ns();
        weft_publish(&w, (uint32_t)(BENCH_WARMUP + i + 1), BENCH_PAYLOAD);
        samples[i] = now_ns() - t0;
    }
    uint64_t t_total = now_ns() - t_start;
    report_latencies("uncontended weft_publish", samples, BENCH_ITERS, t_total);

    // 2. Uncontended claim
    for (size_t i = 0; i < BENCH_WARMUP; i++) {
        (void)weft_r_claim(&w);
    }
    t_start = now_ns();
    for (size_t i = 0; i < BENCH_ITERS; i++) {
        uint64_t t0 = now_ns();
        (void)weft_r_claim(&w);
        samples[i] = now_ns() - t0;
    }
    t_total = now_ns() - t_start;
    report_latencies("uncontended weft_r_claim", samples, BENCH_ITERS, t_total);

    // 3. Concurrent SPSC claim under active writer
    writer_ctx_t ctx = { .w = &w, .publishes = 0 };
    atomic_init(&ctx.stop, false);
    pthread_t wt;
    if (pthread_create(&wt, NULL, spsc_writer, &ctx) != 0) {
        free(samples);
        weft_destroy(&w);
        return 1;
    }

    for (size_t i = 0; i < BENCH_WARMUP; i++) {
        (void)weft_r_claim(&w);
    }
    uint32_t last_seq = 0;
    uint64_t fresh_claims = 0;
    uint64_t stale_returns = 0;
    uint64_t bad_magic = 0;
    t_start = now_ns();
    for (size_t i = 0; i < BENCH_ITERS; i++) {
        uint64_t t0 = now_ns();
        (void)weft_r_claim(&w);
        uint32_t s = weft_r_seq(&w);
        uint32_t m = weft_r_magic(&w);
        samples[i] = now_ns() - t0;
        if (m != 0x54464557u) bad_magic++;
        if (s > last_seq) {
            fresh_claims++;
            last_seq = s;
        } else {
            stale_returns++;
        }
    }
    t_total = now_ns() - t_start;

    atomic_store_explicit(&ctx.stop, true, memory_order_release);
    pthread_join(wt, NULL);

    report_latencies("contended SPSC weft_r_claim", samples, BENCH_ITERS, t_total);
    printf("contended SPSC summary: writer_publishes=%llu fresh=%llu stale=%llu bad_magic=%llu\n",
           (unsigned long long)ctx.publishes,
           (unsigned long long)fresh_claims,
           (unsigned long long)stale_returns,
           (unsigned long long)bad_magic);

    free(samples);
    weft_destroy(&w);
    return bad_magic == 0 ? 0 : 1;
}
