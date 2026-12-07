package dev.weft

import android.annotation.SuppressLint
import dalvik.annotation.optimization.CriticalNative

/**
 * @CriticalNative JNI entrypoints (API 34+ / Android 14+).
 * Registered in weft_jni.c JNI_OnLoad via RegisterNatives.
 * Callers must check Build.VERSION.SDK_INT >= 34 before invoking.
 */
@SuppressLint("NewApi")
internal object CriticalNativeBridge {
    @JvmStatic @CriticalNative external fun triadCurWriteSlot(handle: Long): Int
    @JvmStatic @CriticalNative external fun triadPublishWithTs(
        handle: Long, seq: Int, payloadLen: Int, prodTsNs: Long
    ): Int
    @JvmStatic @CriticalNative external fun triadClaimSlot(handle: Long): Int
    @JvmStatic @CriticalNative external fun triadSlotProdTs(handle: Long): Long

    @JvmStatic @CriticalNative external fun hpCurWriteSlot(handle: Long): Int
    @JvmStatic @CriticalNative external fun hpPublishAndNext(
        handle: Long, prodTsNs: Long, byteLen: Int
    ): Int
    @JvmStatic @CriticalNative external fun hpClaim(handle: Long, readerId: Int): Int
    @JvmStatic @CriticalNative external fun hpRelease(handle: Long, readerId: Int)
    @JvmStatic @CriticalNative external fun hpSlotProdTs(handle: Long, slot: Int): Long

    @JvmStatic @CriticalNative external fun monoNs(): Long
}
