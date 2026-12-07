// weft_hist_test.c — Regression tests for fixed 8 KB log-linear histogram

#include "weft/weft_hist.h"

#include <assert.h>
#include <stdio.h>

_Static_assert(sizeof(weft_hist_t) <= 8256, "weft_hist_t must remain ~8 KB fixed size");

int main(void) {
    weft_hist_t h;
    weft_hist_init(&h);
    assert(weft_hist_percentile_ns(&h, 50.0) == 0);

    // 99 samples at 50 ns, 1 sample at 10,000 ns
    for (int i = 0; i < 99; ++i) {
        weft_hist_record_ns(&h, 50);
    }
    weft_hist_record_ns(&h, 10000);

    uint64_t p50 = weft_hist_percentile_ns(&h, 50.0);
    uint64_t p99 = weft_hist_percentile_ns(&h, 99.0);
    uint64_t p100 = weft_hist_percentile_ns(&h, 100.0);

    assert(p50 >= 48 && p50 <= 64);
    assert(p99 >= 48 && p99 <= 64);
    assert(p100 == 10000);
    assert(h.total_count == 100);

    uint64_t t0 = weft_read_cntvct();
    uint64_t t1 = weft_read_cntvct();
    assert(t1 >= t0);
    assert(weft_cntfrq_hz() > 0);

    printf("weft_hist_test: PASS (p50=%llu ns, p99=%llu ns, max=%llu ns)\n",
           (unsigned long long)p50, (unsigned long long)p99, (unsigned long long)p100);
    return 0;
}
