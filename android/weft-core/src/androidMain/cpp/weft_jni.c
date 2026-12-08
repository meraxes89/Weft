// weft_jni.c — JNI bridge implementation for dev.weft.TriadNative
//
// WHY EXISTS: Bridges Kotlin/JVM callers to the frozen C kernel (core/c/weft.c)
// per 02-KERNEL §4 and WHITEPAPER §8.6.
//
// SAFETY & PANIC SHIELDING:
// Every JNI entry checks pointers / bounds before dereference.
// No uncaught C exceptions cross into the JVM.

#include <jni.h>
#include <stdlib.h>
#include <string.h>
#include <stdio.h>
#include <errno.h>
#include <time.h>
#include <unistd.h>
#include <sched.h>
#include <sys/prctl.h>
#include "weft/weft.h"
#include "weft/fanout.h"
#include "weft/fanout_hp.h"
#include "weft/weft_hist.h"

// Verify 128-byte ARM64 L2 spatial-prefetch isolation on core Triad fields.
_Static_assert(offsetof(weft_t, w_work) - offsetof(weft_t, latest) >= 128,
               "latest and w_work must be >= 128 bytes apart");
_Static_assert(offsetof(weft_t, r_work) - offsetof(weft_t, w_work) >= 128,
               "w_work and r_work must be >= 128 bytes apart");

// I6 teardown helper: revoke the writer, wait a bounded time for the epoch
// ACK (the writer checks `revoked` at the top of every publish and ACKs via
// epoch.fetch_add), then destroy. Per weft.h: destroying while a writer may
// still run without this handshake is a CALLER ERROR — the bridge defends
// the contract so Kotlin callers cannot get it wrong.
static void weft_release_with_i6(weft_t *w) {
    if (!w) return;
    uint32_t pre = weft_epoch(w);          // pre-revoke epoch
    weft_revoke(w);                        // step 1: revoked.store(true, Release)
    (void)weft_reclaim(w, pre, 50);        // steps 2-3: bounded ACK wait (best effort)
    weft_destroy(w);
}

struct steward_native;

typedef struct {
    weft_t w;                       // MUST stay first so (weft_t*)node == &node->w
    struct steward_native *owner;   // NULL when unowned (stewardHandle == 0)
    size_t owner_idx;
} weft_jni_node_t;

typedef struct steward_native {
    weft_jni_node_t **items;
    size_t count;
    size_t capacity;
} steward_native_t;

JNIEXPORT jlong JNICALL
Java_dev_weft_TriadNative_stewardCreate(JNIEnv *env, jobject thiz) {
    (void)env; (void)thiz;
    steward_native_t *s = (steward_native_t*)calloc(1, sizeof(steward_native_t));
    return (jlong)(uintptr_t)s;
}

JNIEXPORT void JNICALL
Java_dev_weft_TriadNative_stewardDestroy(JNIEnv *env, jobject thiz, jlong handle) {
    (void)env; (void)thiz;
    steward_native_t *s = (steward_native_t*)(uintptr_t)handle;
    if (!s) return;
    for (size_t i = 0; i < s->count; i++) {
        weft_jni_node_t *node = s->items[i];
        if (node) {
            node->owner = NULL;
            weft_release_with_i6(&node->w);
            free(node);
            s->items[i] = NULL;
        }
    }
    free(s->items);
    free(s);
}

JNIEXPORT jlong JNICALL
Java_dev_weft_TriadNative_stewardWeft(JNIEnv *env, jobject thiz, jlong stewardHandle, jint elemSize, jint capacity, jint align) {
    (void)env; (void)thiz; (void)align;
    steward_native_t *s = (steward_native_t*)(uintptr_t)stewardHandle;
    size_t payload_max = (size_t)(elemSize * capacity);
    if (payload_max == 0) payload_max = 64;

    weft_jni_node_t *node = (weft_jni_node_t*)calloc(1, sizeof(weft_jni_node_t));
    if (!node) return 0;

    if (weft_init(&node->w, payload_max) != 0) {
        free(node);
        return 0;
    }

    if (s) {
        if (s->count == s->capacity) {
            size_t new_cap = s->capacity == 0 ? 4 : s->capacity * 2;
            weft_jni_node_t **new_items = (weft_jni_node_t**)realloc(s->items, new_cap * sizeof(weft_jni_node_t*));
            if (new_items) {
                s->items = new_items;
                s->capacity = new_cap;
            }
        }
        if (s->count < s->capacity) {
            node->owner = s;
            node->owner_idx = s->count;
            s->items[s->count++] = node;
        } else {
            // Could not register (OOM) — never hand out an untracked Weft:
            // stewardDestroy would leak it. Fail the allocation instead.
            weft_release_with_i6(&node->w);
            free(node);
            return 0;
        }
    }

    return (jlong)(uintptr_t)&node->w;
}

JNIEXPORT void JNICALL
Java_dev_weft_TriadNative_weftRelease(JNIEnv *env, jobject thiz, jlong weftHandle) {
    (void)env; (void)thiz;
    weft_jni_node_t *node = (weft_jni_node_t*)(uintptr_t)weftHandle;
    if (!node) return;
    if (node->owner && node->owner_idx < node->owner->count &&
        node->owner->items[node->owner_idx] == node) {
        node->owner->items[node->owner_idx] = NULL;
        node->owner = NULL;
    }
    weft_release_with_i6(&node->w);
    free(node);
}

JNIEXPORT jobject JNICALL
Java_dev_weft_TriadNative_weftWriterBuffer(JNIEnv *env, jobject thiz, jlong weftHandle) {
    (void)thiz;
    weft_t *w = (weft_t*)(uintptr_t)weftHandle;
    if (!w) return NULL;
    uint8_t *buf = weft_w_begin(w);
    if (!buf) return NULL;
    return (*env)->NewDirectByteBuffer(env, buf, (jlong)w->payload_max);
}

// Publish with an EXPLICIT payload length and sequence number.
//
// Two modes:
//   data != NULL  : `data` must be a direct ByteBuffer; its contents ARE the
//                   frame — exactly payloadLen bytes are copied into the
//                   kernel's writer buffer (weft_w_write_payload), then
//                   published. (The previous bridge ignored the buffer
//                   contents entirely and published the kernel buffer
//                   as-is — passing a fresh buffer silently published
//                   stale bytes. That trap is removed.)
//   data == NULL  : cursor mode — the caller filled the buffer obtained
//                   from weftWriterBuffer(); payloadLen names how much of
//                   it is valid.
//
// seq < 0 selects auto-numbering (t_publish + 1, matching the old behavior).
// Returns 0 (WEFT_PUB_OK) or 1 (WEFT_PUB_DROPPED_REVOKED), -1 on error.
JNIEXPORT jint JNICALL
Java_dev_weft_TriadNative_weftPublish(JNIEnv *env, jobject thiz, jlong weftHandle,
                                      jobject data, jint payloadLen, jint seq) {
    (void)thiz;
    weft_t *w = (weft_t*)(uintptr_t)weftHandle;
    if (!w) return -1;

    uint32_t len = (payloadLen >= 0) ? (uint32_t)payloadLen : w->payload_max;
    if (len > w->payload_max) return -1; // caller error, do not silently clamp

    if (data) {
        void *src = (*env)->GetDirectBufferAddress(env, data);
        jlong cap = (*env)->GetDirectBufferCapacity(env, data);
        if (!src || cap <= 0 || (jlong)len > cap) return -1;
        if (weft_w_write_payload(w, (const uint8_t*)src, len) != 0) return -1;
    }

    uint32_t s = (seq >= 0) ? (uint32_t)seq : (uint32_t)(weft_t_publish(w) + 1);
    weft_pub_result_t res = weft_publish(w, s, len);
    return (jint)res;
}

JNIEXPORT jboolean JNICALL
Java_dev_weft_TriadNative_weftRead(JNIEnv *env, jobject thiz, jlong weftHandle, jobject out) {
    (void)thiz;
    weft_t *w = (weft_t*)(uintptr_t)weftHandle;
    if (!w) return JNI_FALSE;
    uint32_t slot = weft_r_claim(w);
    (void)slot;

    if (out) {
        void *out_ptr = (*env)->GetDirectBufferAddress(env, out);
        jlong out_cap = (*env)->GetDirectBufferCapacity(env, out);
        if (out_ptr && out_cap > 0) {
            size_t copy_len = (size_t)out_cap;
            if (copy_len > w->payload_max) copy_len = w->payload_max;
            weft_r_read_slice(w, (uint8_t*)out_ptr, 16, copy_len);
        }
    }
    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_dev_weft_TriadNative_weftRevoke(JNIEnv *env, jobject thiz, jlong weftHandle) {
    (void)env; (void)thiz;
    weft_t *w = (weft_t*)(uintptr_t)weftHandle;
    if (w) weft_revoke(w);
}

JNIEXPORT jboolean JNICALL
Java_dev_weft_TriadNative_weftReclaim(JNIEnv *env, jobject thiz, jlong weftHandle, jint preRevokeEpoch, jint timeoutMs) {
    (void)env; (void)thiz;
    weft_t *w = (weft_t*)(uintptr_t)weftHandle;
    if (!w) return JNI_FALSE;
    int res = weft_reclaim(w, (uint32_t)preRevokeEpoch, (uint32_t)(timeoutMs > 0 ? timeoutMs : 100));
    return res == 0 ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jlong JNICALL
Java_dev_weft_TriadNative_weftPublishCount(JNIEnv *env, jobject thiz, jlong weftHandle) {
    (void)env; (void)thiz;
    weft_t *w = (weft_t*)(uintptr_t)weftHandle;
    return w ? (jlong)weft_t_publish(w) : 0;
}

JNIEXPORT jlong JNICALL
Java_dev_weft_TriadNative_weftReadCount(JNIEnv *env, jobject thiz, jlong weftHandle) {
    (void)env; (void)thiz;
    weft_t *w = (weft_t*)(uintptr_t)weftHandle;
    return w ? (jlong)weft_t_claim(w) : 0;
}

JNIEXPORT jint JNICALL
Java_dev_weft_TriadNative_weftReaderSeq(JNIEnv *env, jobject thiz, jlong weftHandle) {
    (void)env; (void)thiz;
    weft_t *w = (weft_t*)(uintptr_t)weftHandle;
    return w ? (jint)weft_r_seq(w) : 0;
}

JNIEXPORT jint JNICALL
Java_dev_weft_TriadNative_weftReaderPayloadLen(JNIEnv *env, jobject thiz, jlong weftHandle) {
    (void)env; (void)thiz;
    weft_t *w = (weft_t*)(uintptr_t)weftHandle;
    return w ? (jint)weft_r_payload_len(w) : 0;
}

JNIEXPORT jint JNICALL
Java_dev_weft_TriadNative_weftReaderMagic(JNIEnv *env, jobject thiz, jlong weftHandle) {
    (void)env; (void)thiz;
    weft_t *w = (weft_t*)(uintptr_t)weftHandle;
    return w ? (jint)weft_r_magic(w) : 0;
}

JNIEXPORT jint JNICALL
Java_dev_weft_TriadNative_weftEpoch(JNIEnv *env, jobject thiz, jlong weftHandle) {
    (void)env; (void)thiz;
    weft_t *w = (weft_t*)(uintptr_t)weftHandle;
    return w ? (jint)weft_epoch(w) : 0;
}

JNIEXPORT jboolean JNICALL
Java_dev_weft_TriadNative_weftIsRevoked(JNIEnv *env, jobject thiz, jlong weftHandle) {
    (void)env; (void)thiz;
    weft_t *w = (weft_t*)(uintptr_t)weftHandle;
    return (w && weft_revoked(w)) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jlong JNICALL
Java_dev_weft_TriadNative_weftDropCount(JNIEnv *env, jobject thiz, jlong weftHandle) {
    (void)env; (void)thiz;
    weft_t *w = (weft_t*)(uintptr_t)weftHandle;
    return w ? (jlong)weft_t_drop(w) : 0;
}

JNIEXPORT jlong JNICALL
Java_dev_weft_TriadNative_weftInvalidCount(JNIEnv *env, jobject thiz, jlong weftHandle) {
    (void)env; (void)thiz;
    weft_t *w = (weft_t*)(uintptr_t)weftHandle;
    return w ? (jlong)weft_t_invalid(w) : 0;
}

// ===========================================================================
// Fan-out ring (RFC 0004) — JNI surface over core/c/fanout.{h,c}
// ===========================================================================
// WHY EXISTS: The Triad kernel is 1-writer/1-reader by design; RFC 0004 adds
// the driver-layer multi-consumer ring. The C ring is BYTE-COMPATIBLE with
// core/ts/fanout.ts (layout contract in fanout.h), so one ring serves TS
// (SharedArrayBuffer), Android (this JNI surface), and Flutter (Dart FFI).
// Until this section, Android could not fan out at all.
//
// THREAD DISCIPLINE: none of these entries ever calls back into the JVM
// (no NewStringUTF, no exceptions, no monitor enter), so no
// AttachCurrentThread is ever required — any Java thread may call any
// entry. The PROTOCOL contracts still apply: one writer thread at a time
// (begin/fill/publish from the writer thread only — same contract as the
// kernel's writer), N independent readers from any threads.
//
// DIRECT-BYTEBUFFER LIFETIME (the caller-visible contract):
//   - fanoutBegin() returns a direct ByteBuffer VIEW over the live slot.
//     It is valid until the broadcaster's NEXT begin() (the cursor moves)
//     and dangles after fanoutDestroy() freed the ring — the same stance
//     as weftWriterBuffer() above for the kernel.
//   - fanoutViewBuffer() returns the reader-OWNED copy buffer; stable
//     identity for the reader's lifetime, contents replaced by each claim.
//   - The ByteBuffer objects themselves are ordinary JVM locals/references;
//     the C side never retains one.
//
// Handles are jlong (0 = invalid / allocation failure — panic-shielded,
// never an exception). Lifecycle: fanoutCreate -> fanoutDestroy is the
// broadcaster pair; fanoutReaderCreate* -> fanoutReaderDestroy the reader
// pair; all destroys are idempotent (NULL-safe in C).

// --- Broadcaster lifecycle ---

JNIEXPORT jlong JNICALL
Java_dev_weft_TriadNative_fanoutCreate(JNIEnv *env, jobject thiz, jint payloadBytes, jint slotCount) {
    (void)env; (void)thiz;
    if (payloadBytes <= 0 || slotCount <= 0) return 0;
    weft_fanout_t *f = weft_fanout_new((size_t)payloadBytes, (unsigned)slotCount);
    return (jlong)(uintptr_t)f;
}

// Foreign-ring broadcaster: calloc an EMPTY broadcaster and attach it to
// byte-compatible memory produced by another port (e.g. a TS
// SharedArrayBuffer session shared via a direct ByteBuffer). Frame
// numbering continues from the ring's latestSeq (producer handoff).
JNIEXPORT jlong JNICALL
Java_dev_weft_TriadNative_fanoutCreateForeign(JNIEnv *env, jobject thiz, jobject ringBuf,
                                              jint payloadBytes, jint slotCount) {
    (void)thiz;
    if (!ringBuf || payloadBytes <= 0 || slotCount <= 0) return 0;
    void *ring = (*env)->GetDirectBufferAddress(env, ringBuf);
    jlong cap = (*env)->GetDirectBufferCapacity(env, ringBuf);
    if (!ring || cap <= 0) return 0;
    weft_fanout_t *f = (weft_fanout_t*)calloc(1, sizeof(weft_fanout_t));
    if (!f) return 0;
    if (weft_fanout_attach_writer(f, ring, (size_t)cap,
                                  (size_t)payloadBytes, (unsigned)slotCount) != 0) {
        free(f); // geometry mismatch — fails fast instead of tearing
        return 0;
    }
    return (jlong)(uintptr_t)f;
}

JNIEXPORT jlong JNICALL
Java_dev_weft_TriadNative_fanoutRingBytes(JNIEnv *env, jobject thiz, jint payloadBytes, jint slotCount) {
    (void)env; (void)thiz;
    if (payloadBytes <= 0 || slotCount <= 0) return 0;
    return (jlong)weft_fanout_ring_bytes((size_t)payloadBytes, (unsigned)slotCount);
}

JNIEXPORT void JNICALL
Java_dev_weft_TriadNative_fanoutDestroy(JNIEnv *env, jobject thiz, jlong fanoutHandle) {
    (void)env; (void)thiz;
    weft_fanout_free((weft_fanout_t*)(uintptr_t)fanoutHandle); // NULL-safe, frees ring + struct
}

// --- Broadcaster hot path (writer thread only) ---

JNIEXPORT jobject JNICALL
Java_dev_weft_TriadNative_fanoutBegin(JNIEnv *env, jobject thiz, jlong fanoutHandle) {
    (void)thiz;
    weft_fanout_t *f = (weft_fanout_t*)(uintptr_t)fanoutHandle;
    if (!f) return NULL;
    uint8_t *slot = weft_fanout_begin(f); // invalidates the slot stamp FIRST (FI1 bracket)
    if (!slot) return NULL;
    return (*env)->NewDirectByteBuffer(env, slot, (jlong)f->payload_bytes);
}

JNIEXPORT void JNICALL
Java_dev_weft_TriadNative_fanoutBeginSlot(JNIEnv *env, jobject thiz, jlong fanoutHandle) {
    (void)env; (void)thiz;
    weft_fanout_t *f = (weft_fanout_t*)(uintptr_t)fanoutHandle;
    if (!f) return;
    (void)weft_fanout_begin(f);
}

JNIEXPORT jint JNICALL
Java_dev_weft_TriadNative_fanoutFill(JNIEnv *env, jobject thiz, jlong fanoutHandle,
                                     jobject srcBuf, jint len) {
    (void)thiz;
    weft_fanout_t *f = (weft_fanout_t*)(uintptr_t)fanoutHandle;
    if (!f || !srcBuf || len < 0) return -1;
    void *src = (*env)->GetDirectBufferAddress(env, srcBuf);
    jlong cap = (*env)->GetDirectBufferCapacity(env, srcBuf);
    if (!src || cap <= 0 || (jlong)len > cap) return -1;
    return weft_fanout_fill(f, src, (size_t)len); // words written, or -1
}

JNIEXPORT jlong JNICALL
Java_dev_weft_TriadNative_fanoutPublish(JNIEnv *env, jobject thiz, jlong fanoutHandle) {
    (void)env; (void)thiz;
    weft_fanout_t *f = (weft_fanout_t*)(uintptr_t)fanoutHandle;
    if (!f) return 0;
    return (jlong)weft_fanout_publish(f); // frame seq (0 if no begin — detectable no-op)
}

// --- Broadcaster advisory state (AXIOM T: advisory, never correctness) ---

JNIEXPORT jlong JNICALL
Java_dev_weft_TriadNative_fanoutLatestSeq(JNIEnv *env, jobject thiz, jlong fanoutHandle) {
    (void)env; (void)thiz;
    weft_fanout_t *f = (weft_fanout_t*)(uintptr_t)fanoutHandle;
    if (!f) return 0;
    weft_fanout_debug_t d;
    weft_fanout_debug_stats(f, &d);
    return (jlong)d.latest_seq;
}

JNIEXPORT jlong JNICALL
Java_dev_weft_TriadNative_fanoutPublishes(JNIEnv *env, jobject thiz, jlong fanoutHandle) {
    (void)env; (void)thiz;
    weft_fanout_t *f = (weft_fanout_t*)(uintptr_t)fanoutHandle;
    if (!f) return 0;
    weft_fanout_debug_t d;
    weft_fanout_debug_stats(f, &d);
    return (jlong)d.publishes;
}

// --- Reader lifecycle ---

// In-process fan-out: attach a reader to the broadcaster's own ring (the
// RFC-0004 motivating call — one writer, N consumers across Android threads).
JNIEXPORT jlong JNICALL
Java_dev_weft_TriadNative_fanoutReaderCreate(JNIEnv *env, jobject thiz, jlong fanoutHandle) {
    (void)env; (void)thiz;
    weft_fanout_t *f = (weft_fanout_t*)(uintptr_t)fanoutHandle;
    if (!f || !f->ring) return 0;
    const size_t ring_bytes = weft_fanout_ring_bytes(f->payload_bytes, f->slot_count);
    weft_fanout_reader_t *r =
        weft_fanout_reader_new(f->ring, ring_bytes, f->payload_bytes, f->slot_count);
    return (jlong)(uintptr_t)r;
}

// Foreign ring: attach to byte-compatible memory produced by another port
// (e.g. a TS SharedArrayBuffer session shared via a direct ByteBuffer).
JNIEXPORT jlong JNICALL
Java_dev_weft_TriadNative_fanoutReaderCreateForeign(JNIEnv *env, jobject thiz, jobject ringBuf,
                                                    jint payloadBytes, jint slotCount) {
    (void)thiz;
    if (!ringBuf || payloadBytes <= 0 || slotCount <= 0) return 0;
    void *ring = (*env)->GetDirectBufferAddress(env, ringBuf);
    jlong cap = (*env)->GetDirectBufferCapacity(env, ringBuf);
    if (!ring || cap <= 0) return 0;
    weft_fanout_reader_t *r =
        weft_fanout_reader_new(ring, (size_t)cap, (size_t)payloadBytes, (unsigned)slotCount);
    return (jlong)(uintptr_t)r;
}

JNIEXPORT void JNICALL
Java_dev_weft_TriadNative_fanoutReaderDestroy(JNIEnv *env, jobject thiz, jlong readerHandle) {
    (void)env; (void)thiz;
    weft_fanout_reader_free((weft_fanout_reader_t*)(uintptr_t)readerHandle); // NULL-safe
}

// --- Reader hot path (any thread; one reader per thread by discipline) ---
// The claim record is READER-OWNED and identity-stable until that reader's
// next claim, so claim()/claimFresh()/claimDropped() read back one
// consistent claim across three JNI transitions.

JNIEXPORT jlong JNICALL
Java_dev_weft_TriadNative_fanoutClaim(JNIEnv *env, jobject thiz, jlong readerHandle) {
    (void)env; (void)thiz;
    weft_fanout_reader_t *r = (weft_fanout_reader_t*)(uintptr_t)readerHandle;
    if (!r) return 0;
    return (jlong)weft_fanout_claim(r)->seq;
}

JNIEXPORT jboolean JNICALL
Java_dev_weft_TriadNative_fanoutClaimFresh(JNIEnv *env, jobject thiz, jlong readerHandle) {
    (void)env; (void)thiz;
    weft_fanout_reader_t *r = (weft_fanout_reader_t*)(uintptr_t)readerHandle;
    if (!r) return JNI_FALSE;
    return r->rec.fresh ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jlong JNICALL
Java_dev_weft_TriadNative_fanoutClaimDropped(JNIEnv *env, jobject thiz, jlong readerHandle) {
    (void)env; (void)thiz;
    weft_fanout_reader_t *r = (weft_fanout_reader_t*)(uintptr_t)readerHandle;
    if (!r) return 0;
    return (jlong)r->rec.dropped;
}

// Zero-copy view of the reader's copy buffer (payload_bytes capacity): the
// draw-phase read path — claim(), then read this buffer live.
JNIEXPORT jobject JNICALL
Java_dev_weft_TriadNative_fanoutViewBuffer(JNIEnv *env, jobject thiz, jlong readerHandle) {
    (void)thiz;
    weft_fanout_reader_t *r = (weft_fanout_reader_t*)(uintptr_t)readerHandle;
    if (!r || !r->target) return NULL;
    return (*env)->NewDirectByteBuffer(env, r->target, (jlong)r->payload_bytes);
}

// --- Reader advisory statistics (cold path; AXIOM T) ---

JNIEXPORT jlong JNICALL
Java_dev_weft_TriadNative_fanoutReaderStatsReads(JNIEnv *env, jobject thiz, jlong readerHandle) {
    (void)env; (void)thiz;
    weft_fanout_reader_t *r = (weft_fanout_reader_t*)(uintptr_t)readerHandle;
    weft_fanout_stats_t s;
    if (!r) return 0;
    weft_fanout_reader_stats(r, &s);
    return (jlong)s.reads;
}

JNIEXPORT jlong JNICALL
Java_dev_weft_TriadNative_fanoutReaderStatsFresh(JNIEnv *env, jobject thiz, jlong readerHandle) {
    (void)env; (void)thiz;
    weft_fanout_reader_t *r = (weft_fanout_reader_t*)(uintptr_t)readerHandle;
    weft_fanout_stats_t s;
    if (!r) return 0;
    weft_fanout_reader_stats(r, &s);
    return (jlong)s.fresh;
}

JNIEXPORT jlong JNICALL
Java_dev_weft_TriadNative_fanoutReaderStatsDrops(JNIEnv *env, jobject thiz, jlong readerHandle) {
    (void)env; (void)thiz;
    weft_fanout_reader_t *r = (weft_fanout_reader_t*)(uintptr_t)readerHandle;
    weft_fanout_stats_t s;
    if (!r) return 0;
    weft_fanout_reader_stats(r, &s);
    return (jlong)s.drops;
}

JNIEXPORT jlong JNICALL
Java_dev_weft_TriadNative_fanoutReaderStatsSkipped(JNIEnv *env, jobject thiz, jlong readerHandle) {
    (void)env; (void)thiz;
    weft_fanout_reader_t *r = (weft_fanout_reader_t*)(uintptr_t)readerHandle;
    weft_fanout_stats_t s;
    if (!r) return 0;
    weft_fanout_reader_stats(r, &s);
    return (jlong)s.skipped_mid_overwrite;
}

JNIEXPORT jlong JNICALL
Java_dev_weft_TriadNative_fanoutReaderStatsExhausted(JNIEnv *env, jobject thiz, jlong readerHandle) {
    (void)env; (void)thiz;
    weft_fanout_reader_t *r = (weft_fanout_reader_t*)(uintptr_t)readerHandle;
    weft_fanout_stats_t s;
    if (!r) return 0;
    weft_fanout_reader_stats(r, &s);
    return (jlong)s.torn_exhausted;
}

// ---------------------------------------------------------------------------
// Experiment 2: Pre-mapped Triad & Hazard-Pin Fanout + @CriticalNative Bridge
// ---------------------------------------------------------------------------

JNIEXPORT jobject JNICALL
Java_dev_weft_TriadNative_triadSlotBuffer(JNIEnv *env, jobject thiz, jlong handle, jint slot) {
    (void)thiz;
    weft_t *w = (weft_t*)(uintptr_t)handle;
    if (!w || slot < 0 || slot >= 3) return NULL;
    uint8_t *ptr = weft_slot_payload_ptr(w, (uint32_t)slot);
    if (!ptr) return NULL;
    return (*env)->NewDirectByteBuffer(env, ptr, (jlong)w->payload_max);
}

static jint crit_triad_cur_write_slot(jlong handle) {
    weft_t *w = (weft_t*)(uintptr_t)handle;
    return w ? (jint)w->w_work : -1;
}

static jint crit_triad_publish_with_ts(jlong handle, jint seq, jint payloadLen, jlong prodTsNs) {
    weft_t *w = (weft_t*)(uintptr_t)handle;
    if (!w || payloadLen < 0) return -1;
    weft_w_set_prod_ts(w, (uint64_t)prodTsNs);
    weft_pub_result_t res = weft_publish(w, (uint32_t)seq, (uint32_t)payloadLen);
    return (jint)(((uint32_t)res << 3) | (w->w_work & 0x7u));
}

static jint crit_triad_claim_slot(jlong handle) {
    weft_t *w = (weft_t*)(uintptr_t)handle;
    if (!w) return -1;
    return (jint)weft_r_claim(w);
}

static jlong crit_triad_slot_prod_ts(jlong handle) {
    weft_t *w = (weft_t*)(uintptr_t)handle;
    return w ? (jlong)weft_r_prod_ts(w) : 0L;
}

JNIEXPORT jint JNICALL
Java_dev_weft_TriadNative_triadCurWriteSlot(JNIEnv *env, jobject thiz, jlong handle) {
    (void)env; (void)thiz;
    return crit_triad_cur_write_slot(handle);
}

JNIEXPORT jint JNICALL
Java_dev_weft_TriadNative_triadPublishWithTs(JNIEnv *env, jobject thiz, jlong handle, jint seq, jint payloadLen, jlong prodTsNs) {
    (void)env; (void)thiz;
    return crit_triad_publish_with_ts(handle, seq, payloadLen, prodTsNs);
}

JNIEXPORT jint JNICALL
Java_dev_weft_TriadNative_triadClaimSlot(JNIEnv *env, jobject thiz, jlong handle) {
    (void)env; (void)thiz;
    return crit_triad_claim_slot(handle);
}

JNIEXPORT jlong JNICALL
Java_dev_weft_TriadNative_triadSlotProdTs(JNIEnv *env, jobject thiz, jlong handle) {
    (void)env; (void)thiz;
    return crit_triad_slot_prod_ts(handle);
}

// Wait-Free Hazard-Pin Fanout (fanout_hp.h)
JNIEXPORT jlong JNICALL
Java_dev_weft_TriadNative_hpFanoutCreate(JNIEnv *env, jobject thiz, jint payloadBytes) {
    (void)env; (void)thiz;
    if (payloadBytes <= 0) return 0L;
    return (jlong)(uintptr_t)weft_hp_fanout_create((size_t)payloadBytes);
}

JNIEXPORT void JNICALL
Java_dev_weft_TriadNative_hpFanoutDestroy(JNIEnv *env, jobject thiz, jlong handle) {
    (void)env; (void)thiz;
    weft_hp_fanout_destroy((weft_hp_fanout_t*)(uintptr_t)handle);
}

JNIEXPORT jobject JNICALL
Java_dev_weft_TriadNative_hpFanoutSlotBuffer(JNIEnv *env, jobject thiz, jlong handle, jint slot) {
    (void)thiz;
    weft_hp_fanout_t *f = (weft_hp_fanout_t*)(uintptr_t)handle;
    if (!f || slot < 0 || slot >= (jint)WEFT_HP_SLOTS) return NULL;
    uint8_t *ptr = weft_hp_slot_payload(f, (uint32_t)slot);
    if (!ptr) return NULL;
    return (*env)->NewDirectByteBuffer(env, ptr, (jlong)f->payload_bytes);
}

JNIEXPORT jint JNICALL
Java_dev_weft_TriadNative_hpFanoutReaderAttach(JNIEnv *env, jobject thiz, jlong handle) {
    (void)env; (void)thiz;
    return (jint)weft_hp_reader_attach((weft_hp_fanout_t*)(uintptr_t)handle);
}

JNIEXPORT void JNICALL
Java_dev_weft_TriadNative_hpFanoutReaderDetach(JNIEnv *env, jobject thiz, jlong handle, jint readerId) {
    (void)env; (void)thiz;
    if (readerId < 0) return;
    weft_hp_reader_detach((weft_hp_fanout_t*)(uintptr_t)handle, (uint32_t)readerId);
}

static jint crit_hp_cur_write_slot(jlong handle) {
    return (jint)weft_hp_cur_write_slot((const weft_hp_fanout_t*)(uintptr_t)handle);
}

static jint crit_hp_publish_and_next(jlong handle, jlong prodTsNs, jint byteLen) {
    if (byteLen < 0) return (jint)WEFT_HP_NO_SLOT;
    return (jint)weft_hp_publish_and_next((weft_hp_fanout_t*)(uintptr_t)handle, (uint64_t)prodTsNs, (uint32_t)byteLen);
}

static jint crit_hp_claim(jlong handle, jint readerId) {
    if (readerId < 0) return (jint)WEFT_HP_NO_SLOT;
    return (jint)weft_hp_claim((weft_hp_fanout_t*)(uintptr_t)handle, (uint32_t)readerId);
}

static void crit_hp_release(jlong handle, jint readerId) {
    if (readerId < 0) return;
    weft_hp_release((weft_hp_fanout_t*)(uintptr_t)handle, (uint32_t)readerId);
}

static jlong crit_hp_slot_prod_ts(jlong handle, jint slot) {
    if (slot < 0) return 0L;
    return (jlong)weft_hp_slot_prod_ts((const weft_hp_fanout_t*)(uintptr_t)handle, (uint32_t)slot);
}

static jlong crit_mono_ns(void) {
    return (jlong)weft_mono_ns();
}

JNIEXPORT jint JNICALL
Java_dev_weft_TriadNative_hpFanoutCurWriteSlot(JNIEnv *env, jobject thiz, jlong handle) {
    (void)env; (void)thiz;
    return crit_hp_cur_write_slot(handle);
}

JNIEXPORT jint JNICALL
Java_dev_weft_TriadNative_hpFanoutPublishAndNext(JNIEnv *env, jobject thiz, jlong handle, jlong prodTsNs, jint byteLen) {
    (void)env; (void)thiz;
    return crit_hp_publish_and_next(handle, prodTsNs, byteLen);
}

JNIEXPORT jint JNICALL
Java_dev_weft_TriadNative_hpFanoutClaim(JNIEnv *env, jobject thiz, jlong handle, jint readerId) {
    (void)env; (void)thiz;
    return crit_hp_claim(handle, readerId);
}

JNIEXPORT void JNICALL
Java_dev_weft_TriadNative_hpFanoutRelease(JNIEnv *env, jobject thiz, jlong handle, jint readerId) {
    (void)env; (void)thiz;
    crit_hp_release(handle, readerId);
}

JNIEXPORT jlong JNICALL
Java_dev_weft_TriadNative_hpFanoutSlotProdTs(JNIEnv *env, jobject thiz, jlong handle, jint slot) {
    (void)env; (void)thiz;
    return crit_hp_slot_prod_ts(handle, slot);
}

// Histogram, Native Pacing, CPU Affinity & RSS Forensics
JNIEXPORT jlong JNICALL
Java_dev_weft_TriadNative_histCreate(JNIEnv *env, jobject thiz) {
    (void)env; (void)thiz;
    weft_hist_t *h = (weft_hist_t*)malloc(sizeof(weft_hist_t));
    if (!h) return 0L;
    weft_hist_init(h);
    return (jlong)(uintptr_t)h;
}

JNIEXPORT void JNICALL
Java_dev_weft_TriadNative_histDestroy(JNIEnv *env, jobject thiz, jlong handle) {
    (void)env; (void)thiz;
    free((void*)(uintptr_t)handle);
}

JNIEXPORT void JNICALL
Java_dev_weft_TriadNative_histRecordNs(JNIEnv *env, jobject thiz, jlong handle, jlong ns) {
    (void)env; (void)thiz;
    if (!handle || ns < 0) return;
    weft_hist_record_ns((weft_hist_t*)(uintptr_t)handle, (uint64_t)ns);
}

JNIEXPORT jlong JNICALL
Java_dev_weft_TriadNative_histPercentileNs(JNIEnv *env, jobject thiz, jlong handle, jdouble pct) {
    (void)env; (void)thiz;
    if (!handle) return 0L;
    return (jlong)weft_hist_percentile_ns((const weft_hist_t*)(uintptr_t)handle, (double)pct);
}

JNIEXPORT jlong JNICALL
Java_dev_weft_TriadNative_histCount(JNIEnv *env, jobject thiz, jlong handle) {
    (void)env; (void)thiz;
    weft_hist_t *h = (weft_hist_t*)(uintptr_t)handle;
    return h ? (jlong)h->total_count : 0L;
}

JNIEXPORT void JNICALL
Java_dev_weft_TriadNative_sleepAbsNs(JNIEnv *env, jobject thiz, jlong targetMonoNs) {
    (void)env; (void)thiz;
    if (targetMonoNs <= 0) return;
    struct timespec ts;
    ts.tv_sec = (time_t)(targetMonoNs / 1000000000LL);
    ts.tv_nsec = (long)(targetMonoNs % 1000000000LL);
#ifdef CLOCK_MONOTONIC
    while (clock_nanosleep(CLOCK_MONOTONIC, TIMER_ABSTIME, &ts, NULL) == EINTR) {}
#endif
}

JNIEXPORT jint JNICALL
Java_dev_weft_TriadNative_setTimerSlackNs(JNIEnv *env, jobject thiz, jlong slackNs) {
    (void)env; (void)thiz;
    if (slackNs <= 0) slackNs = 1;
    return (jint)prctl(PR_SET_TIMERSLACK, (unsigned long)slackNs, 0, 0, 0);
}

JNIEXPORT jint JNICALL
Java_dev_weft_TriadNative_pinToCpu(JNIEnv *env, jobject thiz, jint cpuId) {
    (void)env; (void)thiz;
    if (cpuId < 0 || cpuId >= CPU_SETSIZE) return -EINVAL;
    cpu_set_t set;
    CPU_ZERO(&set);
    CPU_SET((int)cpuId, &set);
    if (sched_setaffinity(0, sizeof(set), &set) != 0) {
        return -errno;
    }
    return 0;
}

JNIEXPORT jlong JNICALL
Java_dev_weft_TriadNative_vmRssBytes(JNIEnv *env, jobject thiz) {
    (void)env; (void)thiz;
    FILE *f = fopen("/proc/self/statm", "r");
    if (!f) return -1L;
    unsigned long size_pages = 0, resident_pages = 0;
    int scanned = fscanf(f, "%lu %lu", &size_pages, &resident_pages);
    fclose(f);
    if (scanned != 2) return -1L;
    long page_sz = sysconf(_SC_PAGESIZE);
    return (jlong)resident_pages * (jlong)(page_sz > 0 ? page_sz : 4096L);
}

// On-device kernel microbenchmark (cntvct_el0 single-op + 64-op amortized)
JNIEXPORT jlongArray JNICALL
Java_dev_weft_TriadNative_runKernelMicroBench(JNIEnv *env, jobject thiz, jint payloadBytes, jint iters) {
    (void)thiz;
    jlong out[6] = {0, 0, 0, 0, 0, 0};
    jlongArray arr = (*env)->NewLongArray(env, 6);
    if (!arr || payloadBytes <= 0 || iters < 64) return arr;

    weft_t w;
    if (weft_init(&w, (size_t)payloadBytes) != 0) return arr;
    weft_hp_fanout_t *hp = weft_hp_fanout_create((size_t)payloadBytes);
    if (!hp) { weft_destroy(&w); return arr; }
    int r0 = weft_hp_reader_attach(hp);

    uint64_t freq = weft_cntfrq_hz();
    weft_hist_t h_pub, h_claim, h_hp;
    weft_hist_init(&h_pub);
    weft_hist_init(&h_claim);
    weft_hist_init(&h_hp);

    uint32_t batches = (uint32_t)(iters / 64);
    for (uint32_t b = 0; b < batches; ++b) {
        uint64_t t0 = weft_read_cntvct();
        for (uint32_t k = 0; k < 64u; ++k) {
            weft_publish(&w, b * 64u + k + 1u, (uint32_t)payloadBytes);
        }
        uint64_t t1 = weft_read_cntvct();
        weft_hist_record_ns(&h_pub, weft_ticks_to_ns(t1 - t0, freq) / 64u);

        uint64_t c0 = weft_read_cntvct();
        for (uint32_t k = 0; k < 64u; ++k) {
            (void)weft_r_claim(&w);
        }
        uint64_t c1 = weft_read_cntvct();
        weft_hist_record_ns(&h_claim, weft_ticks_to_ns(c1 - c0, freq) / 64u);

        uint64_t f0 = weft_read_cntvct();
        for (uint32_t k = 0; k < 64u; ++k) {
            (void)weft_hp_publish_and_next(hp, f0, (uint32_t)payloadBytes);
            if (r0 >= 0) (void)weft_hp_claim(hp, (uint32_t)r0);
        }
        uint64_t f1 = weft_read_cntvct();
        weft_hist_record_ns(&h_hp, weft_ticks_to_ns(f1 - f0, freq) / 64u);
    }

    out[0] = (jlong)weft_hist_percentile_ns(&h_pub, 50.0);
    out[1] = (jlong)weft_hist_percentile_ns(&h_pub, 99.0);
    out[2] = (jlong)weft_hist_percentile_ns(&h_claim, 50.0);
    out[3] = (jlong)weft_hist_percentile_ns(&h_claim, 99.0);
    out[4] = (jlong)weft_hist_percentile_ns(&h_hp, 50.0);
    out[5] = (jlong)weft_hist_percentile_ns(&h_hp, 99.0);

    weft_hp_fanout_destroy(hp);
    weft_destroy(&w);
    (*env)->SetLongArrayRegion(env, arr, 0, 6, out);
    return arr;
}

static const JNINativeMethod g_critical_methods[] = {
    { "triadCurWriteSlot",   "(J)I",     (void*)crit_triad_cur_write_slot },
    { "triadPublishWithTs",  "(JIIJ)I",  (void*)crit_triad_publish_with_ts },
    { "triadClaimSlot",      "(J)I",     (void*)crit_triad_claim_slot },
    { "triadSlotProdTs",     "(J)J",     (void*)crit_triad_slot_prod_ts },
    { "hpCurWriteSlot",      "(J)I",     (void*)crit_hp_cur_write_slot },
    { "hpPublishAndNext",    "(JJI)I",   (void*)crit_hp_publish_and_next },
    { "hpClaim",             "(JI)I",    (void*)crit_hp_claim },
    { "hpRelease",           "(JI)V",    (void*)crit_hp_release },
    { "hpSlotProdTs",        "(JI)J",    (void*)crit_hp_slot_prod_ts },
    { "monoNs",              "()J",      (void*)crit_mono_ns }
};

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved) {
    (void)reserved;
    JNIEnv *env = NULL;
    if ((*vm)->GetEnv(vm, (void**)&env, JNI_VERSION_1_6) != JNI_OK || !env) {
        return JNI_ERR;
    }
    jclass cls = (*env)->FindClass(env, "dev/weft/CriticalNativeBridge");
    if (cls) {
        if ((*env)->RegisterNatives(env, cls, g_critical_methods,
                (jint)(sizeof(g_critical_methods) / sizeof(g_critical_methods[0]))) < 0) {
            (*env)->ExceptionClear(env);
        }
        (*env)->DeleteLocalRef(env, cls);
    } else {
        (*env)->ExceptionClear(env);
    }
    return JNI_VERSION_1_6;
}
