package dev.weft

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class TriadNativeJniTest {

    private fun ensureNativeOrSkip(): Boolean {
        val required = System.getenv("WEFT_REQUIRE_JNI") == "true"
        val nativeLib = System.getenv("WEFT_NATIVE_LIB")
        if (!nativeLib.isNullOrBlank()) {
            System.load(nativeLib)
        }
        return try {
            val h = TriadNative.stewardCreate()
            if (h != 0L) {
                TriadNative.stewardDestroy(h)
                true
            } else {
                if (required) throw AssertionError("stewardCreate() returned 0")
                false
            }
        } catch (t: UnsatisfiedLinkError) {
            if (required) throw AssertionError("libweft_core not loaded when WEFT_REQUIRE_JNI=true", t)
            false
        }
    }

    @Test
    fun triadJniPublishAndReadRoundtrip() {
        assumeTrue("libweft_core not loaded on host; skipping JNI test", ensureNativeOrSkip())

        val steward = TriadNative.stewardCreate()
        assertTrue(steward != 0L)
        try {
            val weft = TriadNative.stewardWeft(steward, elemSize = 4, capacity = 16, align = 64)
            assertTrue(weft != 0L)
            val outBuf = ByteBuffer.allocateDirect(64).order(ByteOrder.LITTLE_ENDIAN)
            for (seq in 1..1_000) {
                val wBuf = TriadNative.weftWriterBuffer(weft)
                assertNotNull(wBuf)
                wBuf!!.order(ByteOrder.LITTLE_ENDIAN)
                wBuf.putInt(0, seq)
                wBuf.putInt(4, seq * 17)
                val rc = TriadNative.weftPublish(weft, null, 8, seq)
                assertEquals(0, rc)

                val ok = TriadNative.weftRead(weft, outBuf)
                assertTrue("weftRead failed at seq=$seq", ok)
                assertEquals(seq, outBuf.getInt(0))
                assertEquals(seq * 17, outBuf.getInt(4))
            }

            assertEquals(1_000L, TriadNative.weftPublishCount(weft))
            assertEquals(1_000L, TriadNative.weftReadCount(weft))
        } finally {
            // stewardDestroy frees all stewardWeft instances with the I6 handshake.
            TriadNative.stewardDestroy(steward)
        }

        // Unowned weft (stewardHandle = 0L) is freed directly via weftRelease.
        val standalone = TriadNative.stewardWeft(0L, elemSize = 4, capacity = 4, align = 64)
        assertTrue(standalone != 0L)
        TriadNative.weftRelease(standalone)
    }

    @Test
    fun earlyWeftReleaseBeforeStewardDestroyDoesNotDoubleFree() {
        assumeTrue("libweft_core not loaded on host; skipping JNI test", ensureNativeOrSkip())

        val steward = TriadNative.stewardCreate()
        assertTrue(steward != 0L)
        val w1 = TriadNative.stewardWeft(steward, elemSize = 4, capacity = 8, align = 64)
        val w2 = TriadNative.stewardWeft(steward, elemSize = 4, capacity = 8, align = 64)
        assertTrue(w1 != 0L && w2 != 0L)

        // Release w1 early; stewardDestroy must skip w1 and only free w2.
        TriadNative.weftRelease(w1)
        TriadNative.stewardDestroy(steward)
    }

    @Test
    fun stewardBackedByNativeKernelRoundtrip() {
        assumeTrue("libweft_core not loaded on host; skipping JNI test", ensureNativeOrSkip())

        val steward = Steward()
        val weft = steward.weft<IntArray>(4)
        assertTrue("Expected Steward to bind native handle", weft.nativeHandle != 0L)

        val dst = IntArray(4)
        for (seq in 1..100) {
            val wBuf = weft.wBegin()
            wBuf.putInt(0, seq)
            wBuf.putInt(4, seq * 3)
            assertEquals(PubResult.OK, weft.publish(seq = seq, payloadLen = 8))

            weft.claim()
            weft.rLiveWords(dst)
            assertEquals(seq, dst[0])
            assertEquals(seq * 3, dst[1])
        }
        assertEquals(100L, weft.tPublishCount())
        assertEquals(100L, weft.tClaimCount())

        steward.release(weft)
        steward.releaseAll()
    }

    @Test
    fun nativeWeftMetadataAndZeroAllocViewAndReclaim() {
        assumeTrue("libweft_core not loaded on host; skipping JNI test", ensureNativeOrSkip())

        val steward = Steward()
        val weft = steward.weft<IntArray>(16)
        assertTrue(weft.nativeHandle != 0L)

        val wBuf = weft.wBegin()
        wBuf.putInt(0, 42)
        wBuf.putInt(4, 99)
        assertEquals(PubResult.OK, weft.publish(seq = 7, payloadLen = 8))

        weft.claim()
        assertEquals(7, weft.rSeq())
        assertEquals(WEFT_MAGIC, weft.rMagic())
        assertEquals(8, weft.rPayloadLen())
        assertEquals(7L, weft.rCanary())

        val view1 = weft.rLiveBuf(0)
        val view2 = weft.rLiveBuf(0)
        assertSame("rLiveBuf(0) must reuse pre-allocated DirectByteBuffer", view1, view2)
        assertEquals(42, view1.getInt(0))
        assertEquals(99, view1.getInt(4))

        val dbg = weft.debugState()
        assertEquals(7, dbg.bufs[0].seq)
        assertEquals(1L, dbg.tPublish)

        // I6 revocation + ACK via publish
        val preEpoch = weft.epochVal()
        assertFalse(weft.isRevoked())
        weft.revoke()
        assertTrue(weft.isRevoked())
        assertEquals(PubResult.DROPPED_REVOKED, weft.publish(seq = 8, payloadLen = 8))
        assertEquals(1L, weft.tDropCount())
        assertTrue(weft.reclaim(preEpoch, 100))

        steward.releaseAll()
    }

    @Test
    fun concurrentNativePublishAndClaimHasZeroTornReads() {
        assumeTrue("libweft_core not loaded on host; skipping JNI test", ensureNativeOrSkip())

        val steward = Steward()
        val weft = steward.weft<IntArray>(4)
        val running = AtomicBoolean(true)
        val started = CountDownLatch(1)
        val writerError = AtomicReference<Throwable?>(null)

        val writer = Thread {
            try {
                started.countDown()
                var seq = 1
                while (running.get() && seq <= 25_000) {
                    val buf = weft.wBegin()
                    val check = seq xor 0x5A5A5A5A
                    buf.putInt(0, seq)
                    buf.putInt(4, check)
                    val res = weft.publish(seq = seq, payloadLen = 8)
                    if (res == PubResult.DROPPED_REVOKED) break
                    seq++
                }
            } catch (t: Throwable) {
                writerError.set(t)
            }
        }
        writer.start()
        started.await()

        val dst = IntArray(2)
        for (i in 0 until 10_000) {
            weft.claim()
            val seq = weft.rSeq()
            if (seq > 0) {
                weft.rLiveWords(dst)
                assertEquals("Torn read at seq=$seq", seq xor 0x5A5A5A5A, dst[1])
                assertEquals("Payload seq mismatch", seq, dst[0])
            }
        }

        running.set(false)
        writer.join(2_000)
        val err = writerError.get()
        if (err != null) throw AssertionError("Writer thread failed", err)

        // Drain: claiming twice after writer stops must converge to the last published frame.
        weft.claim()
        val a = weft.rSeq()
        weft.claim()
        val b = weft.rSeq()
        assertTrue("Expected final seq > 0 after drain, got a=$a b=$b", maxOf(a, b) > 0)
        steward.releaseAll()
    }

    @Test
    fun fanoutJniPublishAndClaimRoundtrip() {
        assumeTrue("libweft_core not loaded on host; skipping JNI test", ensureNativeOrSkip())

        val fanout = TriadNative.fanoutCreate(payloadBytes = 16, slotCount = 4)
        assertTrue(fanout != 0L)
        val reader = TriadNative.fanoutReaderCreate(fanout)
        assertTrue(reader != 0L)
        try {
            val src = ByteBuffer.allocateDirect(16).order(ByteOrder.LITTLE_ENDIAN)
            val view = TriadNative.fanoutViewBuffer(reader)
            assertNotNull(view)
            view!!.order(ByteOrder.LITTLE_ENDIAN)

            for (seq in 1..200) {
                assertNotNull(TriadNative.fanoutBegin(fanout))
                src.putInt(0, seq)
                src.putInt(4, seq xor 0x5A5A5A5A)
                assertEquals(4, TriadNative.fanoutFill(fanout, src, 16))
                val pubSeq = TriadNative.fanoutPublish(fanout)
                assertEquals(seq.toLong(), pubSeq)

                val claimed = TriadNative.fanoutClaim(reader)
                assertEquals(seq.toLong(), claimed)
                assertTrue(TriadNative.fanoutClaimFresh(reader))
                assertEquals(0L, TriadNative.fanoutClaimDropped(reader))
                assertEquals(seq, view.getInt(0))
                assertEquals(seq xor 0x5A5A5A5A, view.getInt(4))
            }

            assertEquals(200L, TriadNative.fanoutReaderStatsReads(reader))
            assertEquals(200L, TriadNative.fanoutReaderStatsFresh(reader))
            assertEquals(0L, TriadNative.fanoutReaderStatsDrops(reader))
        } finally {
            TriadNative.fanoutReaderDestroy(reader)
            TriadNative.fanoutDestroy(fanout)
        }
    }
}
