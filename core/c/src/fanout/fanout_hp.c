// fanout_hp.c — Wait-Free Writer / Per-Reader Hazard-Pin Fan-Out Ring

#include "weft/fanout_hp.h"

#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <unistd.h>

static size_t align_up_128(size_t v) {
    return (v + (WEFT_HP_CACHE_LINE - 1u)) & ~(size_t)(WEFT_HP_CACHE_LINE - 1u);
}

weft_hp_fanout_t* weft_hp_fanout_create(size_t payload_bytes) {
    if (payload_bytes == 0 || (payload_bytes % 4u) != 0) return NULL;

    void* obj_mem = NULL;
    if (posix_memalign(&obj_mem, WEFT_HP_CACHE_LINE, sizeof(weft_hp_fanout_t)) != 0 || !obj_mem) {
        return NULL;
    }
    weft_hp_fanout_t* f = (weft_hp_fanout_t*)obj_mem;
    memset(f, 0, sizeof(*f));

    size_t header_plus_payload = sizeof(weft_hp_slot_t) + payload_bytes;
    size_t stride = align_up_128(header_plus_payload);
    size_t arena_bytes = stride * WEFT_HP_SLOTS;

    // Pre-faulted single mmap arena for zero RSS creep during 10-minute soaks.
    void* arena = mmap(NULL, arena_bytes, PROT_READ | PROT_WRITE,
                       MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (arena != MAP_FAILED) {
        f->arena_base = (uint8_t*)arena;
        f->owns_mmap = 1;
        // Touch every 4 KB page during warmup + advise kernel.
        volatile uint8_t* p = (volatile uint8_t*)f->arena_base;
        for (size_t off = 0; off < arena_bytes; off += 4096u) {
            p[off] = 0;
        }
        if (arena_bytes > 0) p[arena_bytes - 1u] = 0;
        (void)madvise(arena, arena_bytes, MADV_WILLNEED);
        (void)mlock(arena, arena_bytes); // Best-effort; ignore EPERM on unprivileged Android
    } else {
        void* fallback = NULL;
        if (posix_memalign(&fallback, WEFT_HP_CACHE_LINE, arena_bytes) != 0 || !fallback) {
            free(f);
            return NULL;
        }
        memset(fallback, 0, arena_bytes);
        f->arena_base = (uint8_t*)fallback;
        f->owns_mmap = 0;
    }

    f->payload_bytes = payload_bytes;
    f->slot_stride = stride;
    f->arena_bytes = arena_bytes;
    f->cur_write_slot = 0u;
    atomic_init(&f->pub_slot, WEFT_HP_NO_SLOT);
    atomic_init(&f->pub_seq, (uint64_t)0);

    for (uint32_t r = 0; r < WEFT_HP_MAX_READERS; ++r) {
        atomic_init(&f->readers[r].pinned_slot, WEFT_HP_NO_SLOT);
        atomic_init(&f->readers[r].active, 0u);
    }
    return f;
}

void weft_hp_fanout_destroy(weft_hp_fanout_t* f) {
    if (!f) return;
    if (f->arena_base) {
        if (f->owns_mmap) {
            (void)munlock(f->arena_base, f->arena_bytes);
            munmap(f->arena_base, f->arena_bytes);
        } else {
            free(f->arena_base);
        }
        f->arena_base = NULL;
    }
    free(f);
}

uint8_t* weft_hp_slot_payload(const weft_hp_fanout_t* f, uint32_t slot) {
    if (!f || slot >= WEFT_HP_SLOTS || !f->arena_base) return NULL;
    weft_hp_slot_t* s = (weft_hp_slot_t*)(f->arena_base + (size_t)slot * f->slot_stride);
    return s->payload;
}

uint32_t weft_hp_cur_write_slot(const weft_hp_fanout_t* f) {
    return f ? f->cur_write_slot : WEFT_HP_NO_SLOT;
}

uint32_t weft_hp_publish_and_next(weft_hp_fanout_t* f, uint64_t prod_ts_ns, uint32_t byte_len) {
    if (!f) return WEFT_HP_NO_SLOT;
    const uint32_t published = f->cur_write_slot;
    weft_hp_slot_t* slot = (weft_hp_slot_t*)(f->arena_base + (size_t)published * f->slot_stride);
    slot->prod_ts_ns = prod_ts_ns;
    slot->byte_len = byte_len <= (uint32_t)f->payload_bytes ? byte_len : (uint32_t)f->payload_bytes;
    const uint64_t next_seq = atomic_load_explicit(&f->pub_seq, memory_order_relaxed) + 1ULL;
    slot->seq = next_seq;

    // 1. Release payload + metadata into pub_slot (seq_cst for Dekker + TSan visibility)
    atomic_store_explicit(&f->pub_slot, published, memory_order_seq_cst);
    atomic_store_explicit(&f->pub_seq, next_seq, memory_order_relaxed);

    // 2. Dekker fence: orders pub_slot store strictly before scanning reader pins
    atomic_thread_fence(memory_order_seq_cst);

    uint32_t used_mask = (1u << published);
    for (uint32_t r = 0; r < WEFT_HP_MAX_READERS; ++r) {
        uint32_t pin = atomic_load_explicit(&f->readers[r].pinned_slot, memory_order_seq_cst);
        if (pin < WEFT_HP_SLOTS) {
            used_mask |= (1u << pin);
        }
    }

    // Wait-free free-slot selection via single-cycle ARM64 RBIT+CLZ (__builtin_ctz)
    uint32_t free_mask = (~used_mask) & ((1u << WEFT_HP_SLOTS) - 1u);
    uint32_t next_w = (uint32_t)__builtin_ctz(free_mask);
    f->cur_write_slot = next_w;
    return next_w;
}

int weft_hp_reader_attach(weft_hp_fanout_t* f) {
    if (!f) return -1;
    for (uint32_t r = 0; r < WEFT_HP_MAX_READERS; ++r) {
        uint32_t expected = 0u;
        if (atomic_compare_exchange_strong_explicit(
                &f->readers[r].active, &expected, 1u,
                memory_order_acq_rel, memory_order_relaxed)) {
            atomic_store_explicit(&f->readers[r].pinned_slot, WEFT_HP_NO_SLOT, memory_order_release);
            return (int)r;
        }
    }
    return -1;
}

void weft_hp_reader_detach(weft_hp_fanout_t* f, uint32_t reader_id) {
    if (!f || reader_id >= WEFT_HP_MAX_READERS) return;
    atomic_store_explicit(&f->readers[reader_id].pinned_slot, WEFT_HP_NO_SLOT, memory_order_release);
    atomic_store_explicit(&f->readers[reader_id].active, 0u, memory_order_release);
}

uint32_t weft_hp_claim(weft_hp_fanout_t* f, uint32_t reader_id) {
    if (!f || reader_id >= WEFT_HP_MAX_READERS) return WEFT_HP_NO_SLOT;
    _Atomic uint32_t* my_pin = &f->readers[reader_id].pinned_slot;
    uint32_t s = atomic_load_explicit(&f->pub_slot, memory_order_seq_cst);
    if (s >= WEFT_HP_SLOTS) {
        return WEFT_HP_NO_SLOT;
    }
    for (;;) {
        // seq_cst (release) orders any prior slot reads strictly before unpinning/repinning
        atomic_store_explicit(my_pin, s, memory_order_seq_cst);
        atomic_thread_fence(memory_order_seq_cst); // Dekker pair with producer
        uint32_t s2 = atomic_load_explicit(&f->pub_slot, memory_order_seq_cst);
        if (__builtin_expect(s2 == s, 1)) {
            return s;
        }
        s = s2;
        if (s >= WEFT_HP_SLOTS) {
            atomic_store_explicit(my_pin, WEFT_HP_NO_SLOT, memory_order_seq_cst);
            return WEFT_HP_NO_SLOT;
        }
    }
}

void weft_hp_release(weft_hp_fanout_t* f, uint32_t reader_id) {
    if (!f || reader_id >= WEFT_HP_MAX_READERS) return;
    atomic_store_explicit(&f->readers[reader_id].pinned_slot, WEFT_HP_NO_SLOT, memory_order_release);
}

uint64_t weft_hp_slot_prod_ts(const weft_hp_fanout_t* f, uint32_t slot) {
    if (!f || slot >= WEFT_HP_SLOTS || !f->arena_base) return 0;
    const weft_hp_slot_t* s = (const weft_hp_slot_t*)(f->arena_base + (size_t)slot * f->slot_stride);
    return s->prod_ts_ns;
}

uint64_t weft_hp_slot_seq(const weft_hp_fanout_t* f, uint32_t slot) {
    if (!f || slot >= WEFT_HP_SLOTS || !f->arena_base) return 0;
    const weft_hp_slot_t* s = (const weft_hp_slot_t*)(f->arena_base + (size_t)slot * f->slot_stride);
    return s->seq;
}

uint32_t weft_hp_slot_byte_len(const weft_hp_fanout_t* f, uint32_t slot) {
    if (!f || slot >= WEFT_HP_SLOTS || !f->arena_base) return 0;
    const weft_hp_slot_t* s = (const weft_hp_slot_t*)(f->arena_base + (size_t)slot * f->slot_stride);
    return s->byte_len;
}
