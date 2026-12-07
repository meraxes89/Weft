// fanout_hp.h — Wait-Free Writer / Per-Reader Hazard-Pin Fan-Out Ring
//
// Zero-copy, zero-contention multi-consumer fanout for ARM64 big.LITTLE SoCs.
//   - 8 pre-faulted slots (64-byte aligned payload for NEON loads/stores)
//   - Up to 6 concurrent readers (invariant: 8 >= 6 + cur_pub + next_write)
//   - Each reader owns an alignas(128) pinned_slot hazard pointer (0 reader-reader bouncing)
//   - Dekker seq_cst fence pair guarantees 0 torn reads and wait-free writer slot selection.

#ifndef WEFT_FANOUT_HP_H
#define WEFT_FANOUT_HP_H

#include <stddef.h>
#include <stdint.h>
#include <stdatomic.h>
#include <stdalign.h>

#define WEFT_HP_CACHE_LINE 128u
#define WEFT_HP_SLOTS      8u
#define WEFT_HP_MAX_READERS 6u
#define WEFT_HP_NO_SLOT    0xFFu

typedef struct {
    alignas(WEFT_HP_CACHE_LINE) uint64_t prod_ts_ns;
    uint64_t seq;
    uint32_t byte_len;
    uint32_t _pad;
    alignas(64) uint8_t payload[];
} weft_hp_slot_t;

typedef struct {
    // Line 0: Read-mostly shared publication index (written only by 1 producer)
    alignas(WEFT_HP_CACHE_LINE) _Atomic uint32_t pub_slot;
    _Atomic uint64_t pub_seq;

    // Line 1: Producer-private state
    alignas(WEFT_HP_CACHE_LINE) uint32_t cur_write_slot;
    size_t payload_bytes;
    size_t slot_stride;
    size_t arena_bytes;
    uint8_t* arena_base;
    int owns_mmap;

    // Lines 2..7: Exclusively owned per-reader hazard pins
    struct {
        alignas(WEFT_HP_CACHE_LINE) _Atomic uint32_t pinned_slot;
        _Atomic uint32_t active;
    } readers[WEFT_HP_MAX_READERS];
} weft_hp_fanout_t;

weft_hp_fanout_t* weft_hp_fanout_create(size_t payload_bytes);
void weft_hp_fanout_destroy(weft_hp_fanout_t* f);

uint8_t* weft_hp_slot_payload(const weft_hp_fanout_t* f, uint32_t slot);
uint32_t weft_hp_cur_write_slot(const weft_hp_fanout_t* f);

// Wait-free publish of cur_write_slot and selection of next guaranteed-unpinned write slot.
uint32_t weft_hp_publish_and_next(weft_hp_fanout_t* f, uint64_t prod_ts_ns, uint32_t byte_len);

// Attach/detach reader slot [0..WEFT_HP_MAX_READERS-1]. Returns -1 if full.
int weft_hp_reader_attach(weft_hp_fanout_t* f);
void weft_hp_reader_detach(weft_hp_fanout_t* f, uint32_t reader_id);

// Claim latest published slot (returns WEFT_HP_NO_SLOT if nothing published yet).
uint32_t weft_hp_claim(weft_hp_fanout_t* f, uint32_t reader_id);
void weft_hp_release(weft_hp_fanout_t* f, uint32_t reader_id);

uint64_t weft_hp_slot_prod_ts(const weft_hp_fanout_t* f, uint32_t slot);
uint64_t weft_hp_slot_seq(const weft_hp_fanout_t* f, uint32_t slot);
uint32_t weft_hp_slot_byte_len(const weft_hp_fanout_t* f, uint32_t slot);

#endif /* WEFT_FANOUT_HP_H */
