package dev.weft

import kotlin.time.TimeSource

private val startMark = TimeSource.Monotonic.markNow()

public actual fun weftNanoTime(): Long = startMark.elapsedNow().inWholeNanoseconds

internal actual fun weftDefaultMainPoster(): (WeftWakeCallback) -> Unit = { cb -> cb.onWake() }

internal actual class WeftAtomicInt actual constructor(initialValue: Int) {
    private var value: Int = initialValue
    actual fun get(): Int = value
    actual fun set(newValue: Int) {
        value = newValue
    }
    actual fun compareAndSet(expect: Int, update: Int): Boolean {
        if (value != expect) return false
        value = update
        return true
    }
    actual fun incrementAndGet(): Int = ++value
    actual fun addAndGet(delta: Int): Int {
        value += delta
        return value
    }
}

internal actual class WeftAtomicLong actual constructor(initialValue: Long) {
    private var value: Long = initialValue
    actual fun get(): Long = value
    actual fun set(newValue: Long) {
        value = newValue
    }
    actual fun incrementAndGet(): Long = ++value
    actual fun addAndGet(delta: Long): Long {
        value += delta
        return value
    }
}
