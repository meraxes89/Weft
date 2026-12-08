package dev.weft

import android.os.Handler
import android.os.Looper
import java.util.concurrent.atomic.AtomicInteger

/**
 * Zero-allocation producer -> consumer wake hook for idle-parked UI frame drivers
 * (`WeftIdlePolicy.AutoPark`).
 *
 * A consumer that has parked its Choreographer polling (no new slots for
 * `idleFrames` consecutive VSYNCs) arms a single pre-allocated [Runnable] here
 * and then performs one final `claimNext()` Dekke re-check. The producer,
 * after `publish()`, calls [WeftAtomicWakeChannel.wakeIfParked] which flips the
 * 4-byte atomic state and re-posts the armed runnable to the UI thread,
 * resuming frame delivery within <= 1 VSYNC without pinning the LTPO panel at
 * 120 Hz while idle.
 *
 * Fast path while animating is a single relaxed atomic load (~2 ns, 0 B
 * allocated, zero JNI overhead); the wake path posts one pre-allocated
 * [Runnable] once per idle burst.
 */
public interface WeftWakeable {
    /** Park: store [runnable] and publish the PARKED state. Called on the UI thread. */
    public fun armWakeCallback(runnable: Runnable)

    /** Un-park: drop [runnable] and return to ARMED. Called on the UI thread. */
    public fun disarmWakeCallback(runnable: Runnable)
}

/**
 * [WeftWakeable] implementation over a single 4-byte [AtomicInteger]
 * (`0 = ARMED`, `1 = PARKED`).
 *
 * The callback field is written *before* the volatile state store so the
 * producer's `PARKED` observation happens-after the callback write (volatile
 * write -> volatile read pairing); a producer that observes `PARKED` is
 * guaranteed to observe the armed runnable.
 *
 * @param poster invoked (from any thread) to hand the armed runnable back to
 * the UI thread. Defaults to `Handler(Looper.getMainLooper())` +
 * `postAtFrontOfQueue`, matching the spec's `uiHandler.postAtFrontOfQueue`.
 */
public class WeftAtomicWakeChannel(
    poster: ((Runnable) -> Unit)? = null,
) : WeftWakeable {

    private val handler by lazy(LazyThreadSafetyMode.NONE) { Handler(Looper.getMainLooper()) }
    private val post: (Runnable) -> Unit = poster ?: { r -> handler.postAtFrontOfQueue(r) }

    @Volatile
    private var wakeCallback: Runnable? = null

    private val wakeState = AtomicInteger(STATE_ARMED)

    /**
     * Producer side: after `publish()`, wake a parked consumer.
     * Returns true when this call flipped PARKED -> ARMED and posted the
     * armed runnable; false on the (hot, allocation-free) ARMED fast path or
     * when another producer won the race.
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

    override fun armWakeCallback(runnable: Runnable) {
        wakeCallback = runnable
        wakeState.set(STATE_PARKED)
    }

    override fun disarmWakeCallback(runnable: Runnable) {
        if (wakeCallback === runnable) {
            wakeCallback = null
        }
        wakeState.set(STATE_ARMED)
    }

    private companion object {
        const val STATE_ARMED = 0
        const val STATE_PARKED = 1
    }
}
