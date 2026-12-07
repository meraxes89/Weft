package dev.weft.sample

import dev.weft.Weft
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.management.ManagementFactory

class SampleFrameAllocTest {

    @Test
    fun sampleLoopAllocatesZeroBytesAndMeetsFrameBudget() {
        val weft = Weft(payloadMax = 512)
        val warmup = 2_000
        val iters = 10_000
        val latenciesNs = LongArray(iters)

        // Warmup JIT
        for (i in 1..warmup) {
            val wBuf = weft.wBegin()
            wBuf.put(0, ((i * 3) and 0xFF).toByte())
            wBuf.put(1, ((i * 7) and 0xFF).toByte())
            weft.publish(seq = i, payloadLen = 2)
            val rBuf = weft.claim()
            val v = rBuf.get(0).toInt() and 0xFF
            if (v < 0) throw AssertionError("unreachable")
        }

        val allocBefore = threadAllocatedBytes()
        for (i in 0 until iters) {
            val t0 = System.nanoTime()
            val seq = warmup + i + 1
            val wBuf = weft.wBegin()
            wBuf.put(0, ((seq * 3) and 0xFF).toByte())
            wBuf.put(1, ((seq * 7) and 0xFF).toByte())
            weft.publish(seq = seq, payloadLen = 2)

            val rBuf = weft.claim()
            val radiusByte = rBuf.get(0).toInt() and 0xFF
            val hueByte = rBuf.get(1).toInt() and 0xFF
            assertEquals((seq * 3) and 0xFF, radiusByte)
            assertEquals((seq * 7) and 0xFF, hueByte)
            latenciesNs[i] = System.nanoTime() - t0
        }
        val allocAfter = threadAllocatedBytes()

        if (allocBefore >= 0L && allocAfter >= 0L) {
            val delta = allocAfter - allocBefore
            assertEquals("Expected 0 bytes allocated across $iters frames, got $delta", 0L, delta)
        }

        latenciesNs.sort()
        val p99Ns = latenciesNs[(iters * 99) / 100]
        // 120 FPS frame budget is 8.33 ms; publish+claim must be < 1 ms even under CI jitter.
        assertTrue("Expected p99 < 1_000_000 ns, got $p99Ns ns", p99Ns < 1_000_000L)
    }

    private fun threadAllocatedBytes(): Long {
        return try {
            val bean = ManagementFactory.getThreadMXBean()
            val supported = bean.javaClass.getMethod("isThreadAllocatedMemorySupported")
            if (supported.invoke(bean) != true) return -1L
            val getter = bean.javaClass.getMethod("getThreadAllocatedBytes", Long::class.javaPrimitiveType)
            getter.invoke(bean, Thread.currentThread().id) as Long
        } catch (_: Throwable) {
            -1L
        }
    }
}
