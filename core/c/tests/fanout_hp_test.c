// fanout_hp_test.c — Regression & stress tests for Wait-Free Hazard-Pin Fanout

#include "weft/fanout_hp.h"
#include "weft/weft_hist.h"

#include <assert.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stddef.h>
#include <stdio.h>
#include <stdlib.h>

// Verify 128-byte L2 spatial-prefetch isolation on all independently mutated lines.
_Static_assert(offsetof(weft_hp_fanout_t, cur_write_slot) - offsetof(weft_hp_fanout_t, pub_slot) >= 128,
               "pub_slot and cur_write_slot must be >= 128 bytes apart");
_Static_assert(offsetof(weft_hp_fanout_t, readers[0]) - offsetof(weft_hp_fanout_t, cur_write_slot) >= 128,
               "cur_write_slot and readers[0] must be >= 128 bytes apart");
_Static_assert(sizeof(((weft_hp_fanout_t*)0)->readers[0]) >= 128,
               "each reader hazard-pin struct must be >= 128 bytes");

#define PAYLOAD_WORDS 256
#define PAYLOAD_BYTES (PAYLOAD_WORDS * 4)

typedef struct {
    weft_hp_fanout_t* f;
    uint32_t reader_id;
    _Atomic int* stop_flag;
    uint64_t claims;
    uint64_t torn_reads;
} reader_arg_t;

static void* reader_worker(void* arg) {
    reader_arg_t* ra = (reader_arg_t*)arg;
    while (!atomic_load_explicit(ra->stop_flag, memory_order_acquire)) {
        uint32_t slot = weft_hp_claim(ra->f, ra->reader_id);
        if (slot == WEFT_HP_NO_SLOT) continue;
        ra->claims++;
        uint64_t seq = weft_hp_slot_seq(ra->f, slot);
        const uint32_t* words = (const uint32_t*)weft_hp_slot_payload(ra->f, slot);
        for (int i = 0; i < PAYLOAD_WORDS; ++i) {
            uint32_t expected = (uint32_t)(seq * 1315423911u + (uint32_t)i);
            if (words[i] != expected) {
                ra->torn_reads++;
                break;
            }
        }
    }
    weft_hp_release(ra->f, ra->reader_id);
    return NULL;
}

static void test_basic_lifecycle_and_attach_bounds(void) {
    assert(weft_hp_fanout_create(0) == NULL);
    assert(weft_hp_fanout_create(6) == NULL);

    weft_hp_fanout_t* f = weft_hp_fanout_create(PAYLOAD_BYTES);
    assert(f != NULL);

    int ids[WEFT_HP_MAX_READERS];
    for (uint32_t i = 0; i < WEFT_HP_MAX_READERS; ++i) {
        ids[i] = weft_hp_reader_attach(f);
        assert(ids[i] == (int)i);
        assert(weft_hp_claim(f, (uint32_t)ids[i]) == WEFT_HP_NO_SLOT);
    }
    assert(weft_hp_reader_attach(f) == -1); // 7th reader rejected

    weft_hp_reader_detach(f, 2);
    assert(weft_hp_reader_attach(f) == 2); // slot 2 reused

    // Publish 1 frame
    uint32_t wslot = weft_hp_cur_write_slot(f);
    uint32_t* wptr = (uint32_t*)weft_hp_slot_payload(f, wslot);
    for (int i = 0; i < PAYLOAD_WORDS; ++i) {
        wptr[i] = (uint32_t)(1u * 1315423911u + (uint32_t)i);
    }
    uint32_t next_w = weft_hp_publish_and_next(f, 123456ULL, PAYLOAD_BYTES);
    assert(next_w != wslot);

    for (uint32_t i = 0; i < WEFT_HP_MAX_READERS; ++i) {
        uint32_t c = weft_hp_claim(f, i);
        assert(c == wslot);
        assert(weft_hp_slot_prod_ts(f, c) == 123456ULL);
        assert(weft_hp_slot_seq(f, c) == 1ULL);
        assert(weft_hp_slot_byte_len(f, c) == PAYLOAD_BYTES);
    }

    weft_hp_fanout_destroy(f);
}

static void test_6_reader_zero_torn_reads(void) {
    weft_hp_fanout_t* f = weft_hp_fanout_create(PAYLOAD_BYTES);
    assert(f != NULL);

    _Atomic int stop = 0;
    pthread_t threads[WEFT_HP_MAX_READERS];
    reader_arg_t args[WEFT_HP_MAX_READERS];

    for (uint32_t r = 0; r < WEFT_HP_MAX_READERS; ++r) {
        int id = weft_hp_reader_attach(f);
        assert(id >= 0);
        args[r].f = f;
        args[r].reader_id = (uint32_t)id;
        args[r].stop_flag = &stop;
        args[r].claims = 0;
        args[r].torn_reads = 0;
        assert(pthread_create(&threads[r], NULL, reader_worker, &args[r]) == 0);
    }

    // Writer hammers 25,000 publishes while 6 concurrent readers verify every word.
    for (uint64_t seq = 1; seq <= 25000ULL; ++seq) {
        uint32_t wslot = weft_hp_cur_write_slot(f);
        uint32_t* wptr = (uint32_t*)weft_hp_slot_payload(f, wslot);
        for (int i = 0; i < PAYLOAD_WORDS; ++i) {
            wptr[i] = (uint32_t)(seq * 1315423911u + (uint32_t)i);
        }
        (void)weft_hp_publish_and_next(f, seq * 1000ULL, PAYLOAD_BYTES);
    }

    atomic_store_explicit(&stop, 1, memory_order_release);
    uint64_t total_claims = 0;
    for (uint32_t r = 0; r < WEFT_HP_MAX_READERS; ++r) {
        pthread_join(threads[r], NULL);
        assert(args[r].torn_reads == 0);
        total_claims += args[r].claims;
    }
    assert(total_claims > 0);
    weft_hp_fanout_destroy(f);
}

int main(void) {
    test_basic_lifecycle_and_attach_bounds();
    test_6_reader_zero_torn_reads();
    printf("fanout_hp_test: PASS (6 readers, 0 torn reads, 128B aligned)\n");
    return 0;
}
