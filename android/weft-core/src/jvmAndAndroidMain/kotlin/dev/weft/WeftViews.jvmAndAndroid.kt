package dev.weft

import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

public actual typealias WeftFloatView = java.nio.FloatBuffer
public actual typealias WeftIntView = java.nio.IntBuffer
public actual typealias WeftByteView = java.nio.ByteBuffer

public actual fun weftNanoTime(): Long = System.nanoTime()

internal actual class WeftAtomicInt actual constructor(initialValue: Int) {
    private val ref = AtomicInteger(initialValue)
    actual fun get(): Int = ref.get()
    actual fun set(newValue: Int) {
        ref.set(newValue)
    }
    actual fun compareAndSet(expect: Int, update: Int): Boolean = ref.compareAndSet(expect, update)
    actual fun incrementAndGet(): Int = ref.incrementAndGet()
    actual fun addAndGet(delta: Int): Int = ref.addAndGet(delta)
}

internal actual class WeftAtomicLong actual constructor(initialValue: Long) {
    private val ref = AtomicLong(initialValue)
    actual fun get(): Long = ref.get()
    actual fun set(newValue: Long) {
        ref.set(newValue)
    }
    actual fun incrementAndGet(): Long = ref.incrementAndGet()
    actual fun addAndGet(delta: Long): Long = ref.addAndGet(delta)
}

private val EMPTY_BYTE_BUF: java.nio.ByteBuffer =
    java.nio.ByteBuffer.allocateDirect(4).order(java.nio.ByteOrder.nativeOrder())
private val EMPTY_FLOAT_BUF: java.nio.FloatBuffer = EMPTY_BYTE_BUF.asFloatBuffer()
private val EMPTY_INT_BUF: java.nio.IntBuffer = EMPTY_BYTE_BUF.asIntBuffer()

public actual fun emptyWeftByteView(): WeftByteView = EMPTY_BYTE_BUF
public actual fun emptyWeftFloatView(): WeftFloatView = EMPTY_FLOAT_BUF
public actual fun emptyWeftIntView(): WeftIntView = EMPTY_INT_BUF
