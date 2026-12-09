package dev.weft

public expect abstract class WeftFloatView {
    public abstract fun get(index: Int): Float
    public abstract fun put(index: Int, value: Float): WeftFloatView
    public fun capacity(): Int
}

public expect abstract class WeftIntView {
    public abstract fun get(index: Int): Int
    public abstract fun put(index: Int, value: Int): WeftIntView
    public fun capacity(): Int
}

public expect abstract class WeftByteView {
    public abstract fun get(index: Int): Byte
    public abstract fun put(index: Int, value: Byte): WeftByteView
    public abstract fun getInt(index: Int): Int
    public abstract fun putInt(index: Int, value: Int): WeftByteView
    public abstract fun getLong(index: Int): Long
    public abstract fun putLong(index: Int, value: Long): WeftByteView
    public abstract fun getFloat(index: Int): Float
    public abstract fun putFloat(index: Int, value: Float): WeftByteView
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
    fun addAndGet(delta: Int): Int
}

internal expect class WeftAtomicLong(initialValue: Long) {
    fun get(): Long
    fun set(newValue: Long)
    fun incrementAndGet(): Long
    fun addAndGet(delta: Long): Long
}

internal expect fun weftDefaultMainPoster(): (WeftWakeCallback) -> Unit

public expect fun emptyWeftByteView(): WeftByteView
public expect fun emptyWeftFloatView(): WeftFloatView
public expect fun emptyWeftIntView(): WeftIntView
