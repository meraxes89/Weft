package dev.weft.compose

import android.os.Build
import android.view.Choreographer
import java.util.IdentityHashMap

internal actual fun supportsHardwareBlur(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S

internal actual class WeftConsumerRegistry actual constructor() {
    private val held = java.util.Collections.synchronizedMap(java.util.WeakHashMap<Any, Any>())
    actual fun retain(key: Any): Boolean = synchronized(held) {
        if (held.containsKey(key)) {
            held.remove(key)
            return false
        }
        held[key] = LEASE
        return true
    }
    actual fun release(key: Any) {
        synchronized(held) { held.remove(key) }
    }
    private companion object { val LEASE = Any() }
}

internal actual fun defaultWeftFrameScheduler(): WeftFrameScheduler = AndroidChoreographerScheduler

private object AndroidChoreographerScheduler : WeftFrameScheduler {
    // One pre-allocated Choreographer.FrameCallback wrapper per WeftFrameCallback (0 B/frame).
    private val wrappers = IdentityHashMap<WeftFrameCallback, Choreographer.FrameCallback>()

    override fun postFrameCallback(callback: WeftFrameCallback) {
        var wrapper = wrappers[callback]
        if (wrapper == null) {
            wrapper = Choreographer.FrameCallback { frameTimeNanos ->
                callback.doFrame(frameTimeNanos)
            }
            wrappers[callback] = wrapper
        }
        Choreographer.getInstance().postFrameCallback(wrapper)
    }

    override fun removeFrameCallback(callback: WeftFrameCallback) {
        val wrapper = wrappers[callback] ?: return
        Choreographer.getInstance().removeFrameCallback(wrapper)
    }
}
