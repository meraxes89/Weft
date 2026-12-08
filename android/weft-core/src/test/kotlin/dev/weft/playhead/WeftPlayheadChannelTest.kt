package dev.weft.playhead

import dev.weft.WeftSlotReader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * StreamifyWeft Workstream 4 — [WeftPlayheadChannel] roundtrip over the real C11
 * hazard-pin fanout on the host JVM (`WEFT_REQUIRE_JNI=true` in CI): verifies the
 * 32-byte [WeftPlayheadLayout] packing published through the IntBuffer word view is
 * readable through `byteView(slot)` with the documented little-endian offsets, that
 * `publishSeek` bumps the seek epoch, and that independent readers claim the same
 * published frame.
 */
class WeftPlayheadChannelTest {

    private fun ensureNativeOrSkip(): Boolean {
        val required = System.getenv("WEFT_REQUIRE_JNI") == "true"
        val nativeLib = System.getenv("WEFT_NATIVE_LIB")
        if (!nativeLib.isNullOrBlank()) {
            try {
                System.load(nativeLib)
            } catch (_: Throwable) {
                // TriadNative may already have loaded it in this JVM.
            }
        }
        return try {
            val steward = dev.weft.TriadNative.stewardCreate()
            if (steward != 0L) {
                dev.weft.TriadNative.stewardDestroy(steward)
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

    private fun WeftSlotReader.closeIfAutoCloseable() {
        // Channel readers are hazard-pinned (WeftHazardReader : AutoCloseable);
        // the WeftSlotReader interface itself does not declare close().
        if (this is AutoCloseable) close()
    }

    @Test
    fun publishRoundtripThroughLayoutAndExtrapolator() {
        assumeTrue("libweft_core not loaded on host; skipping JNI test", ensureNativeOrSkip())

        WeftPlayheadChannel().use { channel ->
            val reader = channel.createReader()
            try {
                val prodTs = System.nanoTime()
                channel.publish(
                    positionMs = 10_000L,
                    durationMs = 213_000L,
                    speed = 1.25f,
                    isPlaying = true,
                    isBuffering = true,
                    discontinuity = false,
                    prodTsNs = prodTs,
                )

                val slot = reader.claimNext(-1)
                assertTrue("reader must claim the published slot", slot >= 0)
                assertEquals(prodTs, reader.slotProdTimestampNs(slot))

                // Binary layout: read straight from the byte view with the documented offsets.
                val buf = reader.byteView(slot)
                assertEquals(10_000L, WeftPlayheadLayout.readPositionMs(buf))
                assertEquals(213_000L, WeftPlayheadLayout.readDurationMs(buf))
                assertEquals(1.25f, WeftPlayheadLayout.readSpeed(buf), 0.0f)
                val flags = WeftPlayheadLayout.readFlags(buf)
                assertTrue(WeftPlayheadLayout.isPlaying(flags))
                assertTrue(WeftPlayheadLayout.isBuffering(flags))
                assertFalse(WeftPlayheadLayout.isDiscontinuity(flags))
                assertEquals(0, WeftPlayheadLayout.readSeekEpoch(buf))

                // And through the extrapolator's ingestSlot path.
                val ext = WeftPlayheadExtrapolator(WeftPlayheadConfig.Direct)
                assertTrue(
                    ext.ingestSlot(buf, reader.slotProdTimestampNs(slot), prodTs),
                )
                assertEquals(10_000L, ext.positionMs)
                assertEquals(213_000L, ext.durationMs)
                assertEquals(1.25f, ext.speed, 0.0f)
                assertTrue(ext.isPlaying)
                assertTrue(ext.isBuffering)
                assertEquals(0, ext.seekEpoch)

                // publishSeek bumps the seek epoch and sets FLAG_DISCONTINUITY.
                val seekTs = System.nanoTime()
                channel.publishSeek(
                    positionMs = 5_000L,
                    durationMs = 213_000L,
                    speed = 1.0f,
                    isPlaying = true,
                    prodTsNs = seekTs,
                )
                val seekSlot = reader.claimNext(slot)
                assertTrue(seekSlot >= 0)
                val seekBuf = reader.byteView(seekSlot)
                assertEquals(5_000L, WeftPlayheadLayout.readPositionMs(seekBuf))
                val seekFlags = WeftPlayheadLayout.readFlags(seekBuf)
                assertTrue(WeftPlayheadLayout.isDiscontinuity(seekFlags))
                assertTrue(WeftPlayheadLayout.isPlaying(seekFlags))
                assertEquals(1, WeftPlayheadLayout.readSeekEpoch(seekBuf))
            } finally {
                reader.closeIfAutoCloseable()
            }
        }
    }

    @Test
    fun independentReadersClaimTheSamePublishedFrame() {
        assumeTrue("libweft_core not loaded on host; skipping JNI test", ensureNativeOrSkip())

        WeftPlayheadChannel().use { channel ->
            val r1 = channel.createReader()
            val r2 = channel.createReader()
            try {
                channel.publish(
                    positionMs = 77_000L,
                    durationMs = 200_000L,
                    speed = 1.0f,
                    isPlaying = true,
                    prodTsNs = System.nanoTime(),
                )
                val s1 = r1.claimNext(-1)
                val s2 = r2.claimNext(-1)
                assertTrue(s1 >= 0 && s2 >= 0)
                assertEquals(
                    WeftPlayheadLayout.readPositionMs(r1.byteView(s1)),
                    WeftPlayheadLayout.readPositionMs(r2.byteView(s2)),
                )
            } finally {
                r1.closeIfAutoCloseable()
                r2.closeIfAutoCloseable()
            }
        }
    }
}
