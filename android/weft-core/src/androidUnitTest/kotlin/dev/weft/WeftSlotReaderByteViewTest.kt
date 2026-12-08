package dev.weft

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.nio.ByteBuffer

/**
 * StreamifyWeft spec §8.1 — `WeftSlotReader.byteView(slot)`:
 * pre-mapped per-reader direct ByteBuffer views with 0 B/frame allocation and
 * independent cursor state per reader (two readers on the same WeftHazardFanout).
 */
class WeftSlotReaderByteViewTest {

    private fun ensureNativeOrSkip(): Boolean {
        val required = System.getenv("WEFT_REQUIRE_JNI") == "true"
        val nativeLib = System.getenv("WEFT_NATIVE_LIB")
        if (!nativeLib.isNullOrBlank()) {
            try {
                System.load(nativeLib)
            } catch (_: Throwable) {
                // TriadNative may already have loaded it.
            }
        }
        return try {
            val steward = TriadNative.stewardCreate()
            if (steward != 0L) {
                TriadNative.stewardDestroy(steward)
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
    fun byteView_zeroAlloc_andIndependentCursors() {
        assumeTrue("libweft_core not loaded on host; skipping JNI test", ensureNativeOrSkip())

        val payloadBytes = 4096
        WeftHazardFanout(payloadBytes).use { fanout ->
            val r1 = fanout.attachReader()
            val r2 = fanout.attachReader()
            try {
                // Publish one frame so both readers can claim a live slot.
                val wSlot = fanout.currentWriteSlot()
                val words = fanout.writeIntView(wSlot)
                for (i in 0 until payloadBytes / 4) {
                    // 0xAABBGGRR little-endian packed payload (R in bits 0..7).
                    words.put(i, (0xFF000000L or (i * 0x010101L).toLong()).toInt())
                }
                fanout.publishAndNext(System.nanoTime())

                val s1 = r1.claimNext(-1)
                val s2 = r2.claimNext(-1)
                assertTrue("reader1 did not claim a slot", s1 >= 0)
                assertTrue("reader2 did not claim a slot", s2 >= 0)
                assertEquals("both readers claim the same published slot", s1, s2)

                // 1) Identity: byteView(slot) returns the SAME pre-mapped view instance
                //    on every call — 1,000 calls, zero new ByteBuffer wrappers.
                val b1 = r1.byteView(s1)
                repeat(1_000) {
                    assertSame("byteView must return the pre-mapped instance", b1, r1.byteView(s1))
                }

                // 2) Zero allocation across those 1,000 calls (HotSpot ThreadMXBean).
                if (HotspotAllocAudit.isAvailable) {
                    val tid = Thread.currentThread().id
                    val before = HotspotAllocAudit.getThreadAllocatedBytes(tid)
                    repeat(1_000) { r1.byteView(s1) }
                    val delta = HotspotAllocAudit.getThreadAllocatedBytes(tid) - before
                    assertEquals("byteView() allocated on the hot path", 0L, delta)
                }

                // 3) Independent cursor state per reader (position/limit mutations
                //    never race across readers on the same channel).
                val b2 = r2.byteView(s1)
                b1.position(17)
                b2.position(34)
                assertEquals(17, r1.byteView(s1).position())
                assertEquals(34, r2.byteView(s1).position())
                assertTrue(b1 !== b2)

                // 4) Both readers' byte views map the SAME native slot arena bytes
                //    (little-endian 0xAABBGGRR packing written above).
                assertEquals(payloadBytes, b1.capacity())
                assertEquals(payloadBytes, b2.capacity())
                for (probe in intArrayOf(0, 1, 42, payloadBytes / 4 - 1)) {
                    val expected = (0xFF000000L or (probe * 0x010101L).toLong()).toInt()
                    assertEquals(expected, r1.byteView(s1).getInt(probe * 4))
                    assertEquals(expected, r2.byteView(s1).getInt(probe * 4))
                }
            } finally {
                r1.close()
                r2.close()
            }
        }
    }

    /** Companion sanity: the per-reader view really is a duplicate over shared memory. */
    @Test
    fun byteView_duplicateViewsShareNativeMemory() {
        assumeTrue("libweft_core not loaded on host; skipping JNI test", ensureNativeOrSkip())

        val payloadBytes = 1024
        WeftHazardFanout(payloadBytes).use { fanout ->
            val r1 = fanout.attachReader()
            val r2 = fanout.attachReader()
            try {
                val wSlot = fanout.currentWriteSlot()
                fanout.writeIntView(wSlot).put(0, 0x11223344)
                fanout.publishAndNext(System.nanoTime())

                val s1 = r1.claimNext(-1)
                val s2 = r2.claimNext(-1)
                assertTrue(s1 >= 0 && s2 >= 0)

                val b1: ByteBuffer = r1.byteView(s1)
                val b2: ByteBuffer = r2.byteView(s1)
                assertEquals(0x11223344, b1.getInt(0))
                assertEquals(0x11223344, b2.getInt(0))
            } finally {
                r1.close()
                r2.close()
            }
        }
    }
}
