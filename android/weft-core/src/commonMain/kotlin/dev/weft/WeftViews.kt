package dev.weft

public expect class WeftFloatView {
    public fun get(index: Int): Float
    public fun put(index: Int, value: Float): WeftFloatView
    public fun capacity(): Int
}

public expect class WeftIntView {
    public fun get(index: Int): Int
    public fun put(index: Int, value: Int): WeftIntView
    public fun capacity(): Int
}

public expect class WeftByteView {
    public fun get(index: Int): Byte
    public fun put(index: Int, value: Byte): WeftByteView
    public fun getInt(index: Int): Int
    public fun putInt(index: Int, value: Int): WeftByteView
    public fun getLong(index: Int): Long
    public fun putLong(index: Int, value: Long): WeftByteView
    public fun getFloat(index: Int): Float
    public fun putFloat(index: Int, value: Float): WeftByteView
    public fun capacity(): Int
}

public inline operator fun WeftFloatView.set(index: Int, value: Float) {
    put(index, value)
}

public inline operator fun WeftIntView.set(index: Int, value: Int) {
    put(index, value)
}

public inline operator fun WeftByteView.set(index: Int, value: Byte) {
    put(index, value)
}

/** Monotonic nanosecond clock (CLOCK_MONOTONIC / System.nanoTime / CLOCK_UPTIME_RAW / performance.now). */
public expect fun weftNanoTime(): Long

internal expect class WeftAtomicInt(initialValue: Int) {
    fun get(): Int
    fun set(newValue: Int)
    fun compareAndSet(expect: Int, update: Int): Boolean
    fun incrementAndGet(): Int
}

internal expect fun weftDefaultMainPoster(): (WeftWakeCallback) -> Unit

public expect fun emptyWeftByteView(): WeftByteView
public expect fun emptyWeftFloatView(): WeftFloatView
public expect fun emptyWeftIntView(): WeftIntView
