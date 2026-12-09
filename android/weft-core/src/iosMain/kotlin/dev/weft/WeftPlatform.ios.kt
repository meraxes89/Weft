package dev.weft

import kotlin.concurrent.AtomicInt
import kotlin.concurrent.AtomicLong
import kotlin.time.TimeSource

private val weftMonotonicEpoch = TimeSource.Monotonic.markNow()

public actual fun weftNanoTime(): Long = weftMonotonicEpoch.elapsedNow().inWholeNanoseconds

internal actual fun weftDefaultMainPoster(): (WeftWakeCallback) -> Unit = { cb -> cb.onWake() }

internal actual class WeftAtomicInt actual constructor(initialValue: Int) {
    private val ref = AtomicInt(initialValue)
    actual fun get(): Int = ref.value
    actual fun set(newValue: Int) {
        ref.value = newValue
    }
    actual fun compareAndSet(expect: Int, update: Int): Boolean = ref.compareAndSet(expect, update)
    actual fun incrementAndGet(): Int = ref.addAndGet(1)
    actual fun addAndGet(delta: Int): Int = ref.addAndGet(delta)
}

internal actual class WeftAtomicLong actual constructor(initialValue: Long) {
    private val ref = AtomicLong(initialValue)
    actual fun get(): Long = ref.value
    actual fun set(newValue: Long) {
        ref.value = newValue
    }
    actual fun incrementAndGet(): Long = ref.addAndGet(1L)
    actual fun addAndGet(delta: Long): Long = ref.addAndGet(delta)
}
