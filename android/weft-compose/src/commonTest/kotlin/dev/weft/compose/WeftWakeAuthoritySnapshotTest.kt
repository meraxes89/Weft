package dev.weft.compose

import kotlin.test.Test
import kotlin.test.assertEquals

class WeftWakeAuthoritySnapshotTest {
    private class NoOpScheduler : WeftFrameScheduler {
        override fun postFrameCallback(callback: WeftFrameCallback) {}
        override fun removeFrameCallback(callback: WeftFrameCallback) {}
    }

    @Test
    fun activeLeaseSnapshotReportsEmptyAndActiveTagsAccurately() {
        val authority = WeftWakeAuthority(NoOpScheduler())
        assertEquals("[]", authority.activeLeaseSnapshot())
        assertEquals(0, authority.activeCount)

        val leaseA = authority.createLease("AppleMusicMesh") {}
        val leaseB = authority.createLease("MiniPlayerHairline") {}
        leaseA.setActive(true)
        assertEquals("[AppleMusicMesh]", authority.activeLeaseSnapshot())

        leaseB.setActive(true)
        assertEquals("[MiniPlayerHairline, AppleMusicMesh]", authority.activeLeaseSnapshot())
        assertEquals(2, authority.activeCount)

        leaseA.release()
        assertEquals("[MiniPlayerHairline]", authority.activeLeaseSnapshot())

        leaseB.release()
        assertEquals("[]", authority.activeLeaseSnapshot())
        assertEquals(0, authority.activeCount)
    }
}
