cmake_minimum_required(VERSION 3.22.1)
project("weft_core")

set(CMAKE_C_STANDARD 11)
set(CMAKE_C_STANDARD_REQUIRED ON)

include_directories(
    ${CMAKE_CURRENT_SOURCE_DIR}
    ${CMAKE_CURRENT_SOURCE_DIR}/../../../../../core/c/include
)

add_library(weft_core SHARED
    weft_jni.c
    ${CMAKE_CURRENT_SOURCE_DIR}/../../../../../core/c/src/triad/weft.c
    # RFC 0004 fan-out ring (driver layer — the JNI fanout* surface in
    # weft_jni.c binds it; byte-compatible with core/ts/fanout.ts).
    ${CMAKE_CURRENT_SOURCE_DIR}/../../../../../core/c/src/fanout/fanout.c
    # Wait-free per-reader hazard-pin fan-out ring (Experiment 2 / ADR-0002).
    ${CMAKE_CURRENT_SOURCE_DIR}/../../../../../core/c/src/fanout/fanout_hp.c
    # Issue #17-1: the claim seam's SIMD copy dispatcher (runtime
    # probe: NEON on aarch64, scalar elsewhere — no NDK flags needed).
    ${CMAKE_CURRENT_SOURCE_DIR}/../../../../../core/c/src/fanout/fanout_simd.c
)

if(ANDROID_ABI STREQUAL "arm64-v8a")
    target_compile_options(weft_core PRIVATE -moutline-atomics)
endif()

add_library(weft_alloc_audit SHARED
    weft_alloc_audit.c
)

target_link_libraries(weft_alloc_audit
    log
)

target_link_libraries(weft_core
    android
    log
)

# Same feature-macro stance as core/c/Makefile (posix_memalign under strict
# C11 needs it on glibc; bionic ignores it harmlessly).
target_compile_definitions(weft_core PRIVATE _GNU_SOURCE)
