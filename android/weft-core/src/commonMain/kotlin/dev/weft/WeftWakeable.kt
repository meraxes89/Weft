package dev.weft

import kotlin.concurrent.Volatile

/**
 * Zero-allocation callback invoked when a parked consumer (`WeftIdlePolicy.AutoPark`)
 * is woken by a producer publish.
 */
public fun interface WeftWakeCallback {
    public fun onWake()
}

/**
 * Zero-allocation producer -> consumer wake hook for idle-parked UI frame drivers
 * (`WeftIdlePolicy.AutoPark`).
 */
public interface WeftWakeable {
    /** Park: store [callback] and publish the PARKED state. */
    public fun armWakeCallback(callback: WeftWakeCallback)

    /** Un-park: drop [callback] and return to ARMED. */
    public fun disarmWakeCallback(callback: WeftWakeCallback)
}

/**
 * [WeftWakeable] implementation over a single 4-byte [WeftAtomicInt]
 * (`0 = ARMED`, `1 = PARKED`).
 */
public class WeftAtomicWakeChannel(
    poster: ((WeftWakeCallback) -> Unit)? = null,
) : WeftWakeable {

    private val post: (WeftWakeCallback) -> Unit = poster ?: weftDefaultMainPoster()

    @Volatile
    private var wakeCallback: WeftWakeCallback? = null

    private val wakeState = WeftAtomicInt(STATE_ARMED)

    /**
     * Producer side: after `publish()`, wake a parked consumer.
     */
    public fun wakeIfParked(): Boolean {
        if (wakeState.get() != STATE_PARKED) return false
        if (!wakeState.compareAndSet(STATE_PARKED, STATE_ARMED)) return false
        val callback = wakeCallback
        if (callback != null) {
            wakeCallback = null
            post(callback)
        }
        return true
    }

    /** Current state: `0 = ARMED`, `1 = PARKED` (diagnostics / tests). */
    public fun state(): Int = wakeState.get()

    override fun armWakeCallback(callback: WeftWakeCallback) {
        wakeCallback = callback
        wakeState.set(STATE_PARKED)
    }

    override fun disarmWakeCallback(callback: WeftWakeCallback) {
        if (wakeCallback === callback) {
            wakeCallback = null
        }
        wakeState.set(STATE_ARMED)
    }

    private companion object {
        const val STATE_ARMED = 0
        const val STATE_PARKED = 1
    }
}
