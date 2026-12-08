package dev.weft.compose.shader

import androidx.compose.ui.graphics.RenderEffect as ComposeRenderEffect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.IntBuffer

/**
 * StreamifyWeft spec §8.1 — cursor-indexed [WeftUniformScopeImpl] dirty tracking:
 * pushing identical floats (and within-epsilon jitter) for 120 frames rebuilds the
 * RenderEffect exactly ONCE (frame 0); a single float perturbed by 1e-3 (> epsilon)
 * triggers exactly one more rebuild. Steady state must also skip the uniform JNI calls.
 */
class UniformDirtyTrackerTest {

    private class CountingBackend : WeftShaderBackend {
        override val supportsAgsl: Boolean = true
        override val supportsBlurFallback: Boolean = false

        var buildCount = 0
            private set
        var floatPushCount = 0
            private set

        override fun setFloat2(name: String, v0: Float, v1: Float) {
            floatPushCount++
        }

        override fun buildRuntimeRenderEffect(inputShaderName: String): ComposeRenderEffect? {
            buildCount++
            return null
        }
    }

    private class FrameDriver(
        private val scope: WeftUniformScopeImpl,
        private val backend: CountingBackend,
    ) {
        /**
         * Simulates one WeftShaderEffectNode.doFrame AGSL pass.
         * [forceDirty] additionally invokes scope.markDirty() inside the uniform lambda —
         * the documented call site for "something outside the epsilon model changed".
         */
        fun run(frame: Long, v0: Float, v1: Float, forceDirty: Boolean = false): Boolean {
            scope.beginPass(0, FLOATS, INTS, frame, frame - 1_000_000L)
            scope.setFloat("uSize", v0, v1)
            if (forceDirty) scope.markDirty()
            val dirty = scope.endPass()
            if (dirty) backend.buildRuntimeRenderEffect("content")
            return dirty
        }

        companion object {
            val BYTES: ByteBuffer = ByteBuffer.allocateDirect(64).order(ByteOrder.nativeOrder())
            val FLOATS: FloatBuffer = BYTES.asFloatBuffer()
            val INTS: IntBuffer = BYTES.asIntBuffer()
        }
    }

    @Test
    fun steadyStateZeroRenderEffectRebuild() {
        val backend = CountingBackend()
        val scope = WeftUniformScopeImpl(backend, epsilon = 1e-4f)
        val driver = FrameDriver(scope, backend)
        val frameNanos = 8_333_333L // 120 Hz

        // Frame 0: first pass is the mandatory initial push — exactly 1 wrap.
        assertTrue(driver.run(1L * frameNanos, 10f, 20f))
        assertEquals(1, backend.buildCount)
        assertEquals(1, backend.floatPushCount)

        // Frames 1..119: identical values — 0 rebuilds, 0 uniform JNI calls.
        for (f in 1 until 120) {
            assertFalse("frame $f must be clean", driver.run((f + 1) * frameNanos, 10f, 20f))
        }
        assertEquals("steady state must not rebuild the RenderEffect", 1, backend.buildCount)
        assertEquals("steady state must skip setFloatUniform JNI calls", 1, backend.floatPushCount)

        // Within-epsilon jitter (5e-5 < 1e-4): still clean.
        assertFalse(driver.run(121L * frameNanos, 10f + 5e-5f, 20f))
        assertEquals(1, backend.buildCount)

        // One float perturbed by 1e-3 > epsilon: exactly one more wrap.
        assertTrue(driver.run(122L * frameNanos, 10.001f, 20f))
        assertEquals(2, backend.buildCount)
        assertEquals(2, backend.floatPushCount)
    }

    @Test
    fun markDirty_forcesRebuildRegardlessOfEpsilon() {
        val backend = CountingBackend()
        val scope = WeftUniformScopeImpl(backend, epsilon = 1e-4f)
        val driver = FrameDriver(scope, backend)

        assertTrue(driver.run(1L, 10f, 20f))
        assertFalse(driver.run(2L, 10f, 20f)) // clean steady state

        // markDirty() inside the uniform lambda forces the wrap even though every
        // uniform is identical (epsilon-identical).
        assertTrue(driver.run(3L, 10f, 20f, forceDirty = true))
        assertEquals(2, backend.buildCount)

        // The forced dirty state is consumed: the following identical frame is clean again.
        assertFalse(driver.run(4L, 10f, 20f))
        assertEquals(2, backend.buildCount)
    }

    @Test
    fun geometryChange_forcesFullRebuild() {
        val backend = CountingBackend()
        val scope = WeftUniformScopeImpl(backend, epsilon = 1e-4f)
        val driver = FrameDriver(scope, backend)

        assertTrue(driver.run(1L, 10f, 20f))
        assertFalse(driver.run(2L, 10f, 20f))

        // Resize forces the next pass dirty (uniforms depend on geometry).
        scope.updateGeometry(1024f, 768f, 2.5f)
        assertTrue(driver.run(3L, 10f, 20f))
        assertEquals(2, backend.buildCount)

        // Same geometry reported again: no spurious rebuild.
        scope.updateGeometry(1024f, 768f, 2.5f)
        assertFalse(driver.run(4L, 10f, 20f))
        assertEquals(2, backend.buildCount)
    }
}
