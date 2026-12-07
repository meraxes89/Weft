package dev.weft.sample

import dev.weft.Steward
import dev.weft.Weft
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class SampleFrameAllocTest {

    @Test
    fun drawPhaseClaimAndReadAllocatesZeroBytesAndMeetsFrameBudget() {
        val weft = Weft(payloadMax = 512)
        assertZeroAllocAndBudget(weft, useLiveBuf = false)
    }

    @Test
    fun nativeStewardDrawPhaseClaimAndLiveBufAllocatesZeroBytes() {
        val nativeLib = System.getenv("WEFT_NATIVE_LIB")
        if (!nativeLib.isNullOrBlank()) {
            System.load(nativeLib)
        }
        val steward = Steward()
        val weft = steward.weft<ByteArray>(512)
        assumeTrue("libweft_core not loaded on host; skipping native alloc test", weft.nativeHandle != 0L)
        try {
            assertZeroAllocAndBudget(weft, useLiveBuf = true)
        } finally {
            steward.releaseAll()
        }
    }

    private fun assertZeroAllocAndBudget(weft: Weft, useLiveBuf: Boolean) {
        val dst = IntArray(4)
        val warmup = 2_000
        val iters = 10_000
        val latenciesNs = LongArray(iters)

        for (i in 1..warmup) {
            val wBuf = weft.wBegin()
            wBuf.putInt(0, i)
            weft.publish(seq = i, payloadLen = 4)
            weft.claim()
            if (useLiveBuf) {
                assertEquals(i, weft.rLiveBuf(0).getInt(0))
            } else {
                weft.rLiveWords(dst)
                assertEquals(i, dst[0])
            }
        }

        var totalAllocBytes = 0L
        for (i in 0 until iters) {
            val seq = warmup + i + 1
            val wBuf = weft.wBegin()
            wBuf.putInt(0, seq)
            weft.publish(seq = seq, payloadLen = 4)

            val before = threadAllocatedBytes()
            val t0 = System.nanoTime()
            weft.claim()
            val observed = if (useLiveBuf) {
                weft.rLiveBuf(0).getInt(0)
            } else {
                weft.rLiveWords(dst)
                dst[0]
            }
            val rSeq = weft.rSeq()
            latenciesNs[i] = System.nanoTime() - t0
            val after = threadAllocatedBytes()

            if (before >= 0L && after >= 0L) {
                totalAllocBytes += (after - before)
            }
            assertEquals(seq, rSeq)
            assertEquals(seq, observed)
        }

        assertEquals(
            "Expected 0 bytes allocated in draw-phase claim+read across $iters frames, got $totalAllocBytes",
            0L,
            totalAllocBytes
        )

        latenciesNs.sort()
        val p99Ns = latenciesNs[(iters * 99) / 100]
        // 120 FPS frame budget is 8.33 ms; draw-phase claim+read must be < 1 ms.
        assertTrue("Expected p99 < 1_000_000 ns, got $p99Ns ns", p99Ns < 1_000_000L)
    }

    private fun threadAllocatedBytes(): Long {
        return try {
            val factoryClass = Class.forName("java.lang.management.ManagementFactory")
            val getBean = factoryClass.getMethod("getThreadMXBean")
            val bean = getBean.invoke(null)
            val supported = bean.javaClass.getMethod("isThreadAllocatedMemorySupported")
            if (supported.invoke(bean) != true) return -1L
            val getter = bean.javaClass.getMethod("getThreadAllocatedBytes", Long::class.javaPrimitiveType)
            getter.invoke(bean, Thread.currentThread().id) as Long
        } catch (_: Throwable) {
            -1L
        }
    }
}
