// weft_alloc_audit.c — Dedicated JVMTI per-thread allocation audit agent
//
// Attached ONLY in dedicated alloc-audit runs (never during timing runs).
// Counts VMObjectAlloc events on main, weft-producer, and weft-reader-*
// while ignoring weft-gc-noise (the intentional ~32 MB/s GC noise thread).

#if defined(__has_include) && __has_include(<jvmti.h>)
#define WEFT_HAS_JVMTI 1
#include <jvmti.h>
#else
#define WEFT_HAS_JVMTI 0
#endif
#include <jni.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdint.h>
#include <string.h>
#include <android/log.h>

static _Atomic uint64_t g_hot_alloc_count = 0;
static _Atomic uint64_t g_hot_alloc_bytes = 0;
static _Atomic uint64_t g_gc_noise_bytes  = 0;
static _Atomic int      g_armed           = 0;

#if WEFT_HAS_JVMTI
static void JNICALL on_vm_object_alloc(
    jvmtiEnv* jvmti_env,
    JNIEnv* jni_env,
    jthread thread,
    jobject object,
    jclass object_klass,
    jlong size
) {
    (void)jvmti_env; (void)jni_env; (void)thread; (void)object; (void)object_klass;
    if (!atomic_load_explicit(&g_armed, memory_order_relaxed)) return;

    char name[32];
    name[0] = '\0';
    pthread_getname_np(pthread_self(), name, sizeof(name));

    if (strncmp(name, "weft-gc-noise", 13) == 0 || strncmp(name, "weft-bench-gc", 13) == 0) {
        atomic_fetch_add_explicit(&g_gc_noise_bytes, (uint64_t)size, memory_order_relaxed);
        return;
    }

    if (strcmp(name, "main") == 0 ||
        strncmp(name, "weft-producer", 13) == 0 ||
        strncmp(name, "weft-bench-prod", 15) == 0 ||
        strncmp(name, "weft-reader", 11) == 0 ||
        strncmp(name, "weft-fanout-bg", 14) == 0) {
        atomic_fetch_add_explicit(&g_hot_alloc_count, 1ULL, memory_order_relaxed);
        atomic_fetch_add_explicit(&g_hot_alloc_bytes, (uint64_t)size, memory_order_relaxed);
    }
}

JNIEXPORT jint JNICALL Agent_OnAttach(JavaVM* vm, char* options, void* reserved) {
    (void)options; (void)reserved;
    jvmtiEnv* jvmti = NULL;
    if ((*vm)->GetEnv(vm, (void**)&jvmti, JVMTI_VERSION_1_2) != JNI_OK || !jvmti) {
        return JNI_ERR;
    }
    jvmtiCapabilities caps;
    memset(&caps, 0, sizeof(caps));
    caps.can_generate_vm_object_alloc_events = 1;
    if ((*jvmti)->AddCapabilities(jvmti, &caps) != JVMTI_ERROR_NONE) {
        return JNI_ERR;
    }
    jvmtiEventCallbacks cbs;
    memset(&cbs, 0, sizeof(cbs));
    cbs.VMObjectAlloc = &on_vm_object_alloc;
    if ((*jvmti)->SetEventCallbacks(jvmti, &cbs, sizeof(cbs)) != JVMTI_ERROR_NONE) {
        return JNI_ERR;
    }
    if ((*jvmti)->SetEventNotificationMode(jvmti, JVMTI_ENABLE, JVMTI_EVENT_VM_OBJECT_ALLOC, NULL) != JVMTI_ERROR_NONE) {
        return JNI_ERR;
    }
    __android_log_print(ANDROID_LOG_INFO, "WeftAllocAudit", "JVMTI VMObjectAlloc agent attached");
    return JNI_OK;
}
#else
JNIEXPORT jint JNICALL Agent_OnAttach(JavaVM* vm, char* options, void* reserved) {
    (void)vm; (void)options; (void)reserved;
    __android_log_print(ANDROID_LOG_WARN, "WeftAllocAudit", "Built without jvmti.h; alloc audit agent unavailable");
    return JNI_ERR;
}
#endif

JNIEXPORT void JNICALL Java_dev_weft_TriadNative_allocAuditReset(JNIEnv* env, jclass cls, jboolean armed) {
    (void)env; (void)cls;
    atomic_store_explicit(&g_hot_alloc_count, 0ULL, memory_order_relaxed);
    atomic_store_explicit(&g_hot_alloc_bytes, 0ULL, memory_order_relaxed);
    atomic_store_explicit(&g_gc_noise_bytes, 0ULL, memory_order_relaxed);
    atomic_store_explicit(&g_armed, armed ? 1 : 0, memory_order_release);
}

JNIEXPORT jlong JNICALL Java_dev_weft_TriadNative_allocAuditHotCount(JNIEnv* env, jclass cls) {
    (void)env; (void)cls;
    return (jlong)atomic_load_explicit(&g_hot_alloc_count, memory_order_acquire);
}

JNIEXPORT jlong JNICALL Java_dev_weft_TriadNative_allocAuditHotBytes(JNIEnv* env, jclass cls) {
    (void)env; (void)cls;
    return (jlong)atomic_load_explicit(&g_hot_alloc_bytes, memory_order_acquire);
}

JNIEXPORT jlong JNICALL Java_dev_weft_TriadNative_allocAuditGcNoiseBytes(JNIEnv* env, jclass cls) {
    (void)env; (void)cls;
    return (jlong)atomic_load_explicit(&g_gc_noise_bytes, memory_order_acquire);
}
