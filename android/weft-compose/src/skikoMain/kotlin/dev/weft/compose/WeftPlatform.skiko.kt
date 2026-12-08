package dev.weft.compose

import androidx.compose.runtime.withFrameNanos
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

internal actual fun supportsHardwareBlur(): Boolean = true

internal actual class WeftConsumerRegistry actual constructor() {
    private val held = mutableListOf<Any>()
    actual fun retain(key: Any): Boolean {
        for (i in held.indices) {
            if (held[i] === key) {
                held.removeAt(i)
                return false
            }
        }
        held.add(key)
        return true
    }
    actual fun release(key: Any) {
        for (i in held.indices) {
            if (held[i] === key) {
                held.removeAt(i)
                return
            }
        }
    }
}

internal actual fun defaultWeftFrameScheduler(): WeftFrameScheduler = SkikoFrameScheduler

private object SkikoFrameScheduler : WeftFrameScheduler {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val active = mutableListOf<WeftFrameCallback>()
    private val dispatchSnapshot = mutableListOf<WeftFrameCallback>()
    private var loopJob: Job? = null

    override fun postFrameCallback(callback: WeftFrameCallback) {
        if (!active.contains(callback)) {
            active.add(callback)
        }
        if (loopJob?.isActive != true) {
            loopJob = scope.launch {
                while (isActive && active.isNotEmpty()) {
                    val frameNanos = withFrameNanos { it }
                    if (active.isEmpty()) break
                    dispatchSnapshot.clear()
                    dispatchSnapshot.addAll(active)
                    active.clear()
                    for (i in dispatchSnapshot.indices) {
                        dispatchSnapshot[i].doFrame(frameNanos)
                    }
                    dispatchSnapshot.clear()
                }
            }
        }
    }

    override fun removeFrameCallback(callback: WeftFrameCallback) {
        active.remove(callback)
        if (active.isEmpty()) {
            loopJob?.cancel()
            loopJob = null
        }
    }
}
