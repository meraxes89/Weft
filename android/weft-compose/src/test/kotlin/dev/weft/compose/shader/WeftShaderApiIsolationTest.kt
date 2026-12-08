package dev.weft.compose.shader

import android.graphics.Paint
import android.os.Build
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import dev.weft.WeftSlotReader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.IntBuffer

/**
 * StreamifyWeft spec §8.1 — AOSP Catch #4: instantiating the public modifier factories,
 * the modifier nodes, and the scope across API 26-35 must resolve the correct backend
 * with ZERO `NoClassDefFoundError` / `VerifyError`. Any of the assertions below would
 * throw on class linkage if a node, scope, or element signature leaked
 * `android.graphics.RuntimeShader` (API 33) or `android.graphics.RenderEffect` (API 31).
 *
 * NATIVE graphics mode routes the API 31+ assertions through the REAL Skia-backed
 * `RenderEffect`/`RuntimeShader` implementations.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 30, 31, 32, 33, 35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class WeftShaderApiIsolationTest {

    private class FakeSlotReader : WeftSlotReader {
        private val buf = ByteBuffer.allocateDirect(64).order(ByteOrder.nativeOrder())
        override fun claimNext(prevSlot: Int): Int = -1
        override fun releaseSlot(slot: Int) {}
        override fun slotProdTimestampNs(slot: Int): Long = 0L
        override fun floatView(slot: Int): FloatBuffer = buf.asFloatBuffer()
        override fun intView(slot: Int): IntBuffer = buf.asIntBuffer()
        override fun byteView(slot: Int): ByteBuffer = buf
    }

    private val agslSource = """
        uniform shader content;
        uniform float2 uSize;
        uniform int uMode;
        uniform half4 uTint;
        half4 main(float2 fragCoord) {
            return content.eval(fragCoord) * half4(0.5) + uTint + half4(float(uMode));
        }
    """.trimIndent()

    private val emptyFloats: FloatBuffer =
        ByteBuffer.allocateDirect(64).order(ByteOrder.nativeOrder()).asFloatBuffer()
    private val emptyInts: IntBuffer =
        ByteBuffer.allocateDirect(64).order(ByteOrder.nativeOrder()).asIntBuffer()

    @Test
    fun `noClassLinkageBelowTargetApi`() {
        val sdk = Build.VERSION.SDK_INT

        // --- 1) Backend SDK dispatch (real Build.VERSION.SDK_INT path) ---
        val backend = WeftShaderBackendFactory.create(agslSource)
        when {
            sdk >= 33 -> {
                assertTrue("API $sdk must resolve Agsl33Backend", backend is Agsl33Backend)
                assertTrue(backend.supportsAgsl)
                assertFalse(backend.supportsBlurFallback)

                // Full AGSL uniform/RenderEffect path executes with zero linkage errors.
                val scope = WeftUniformScopeImpl(backend, 1e-4f)
                scope.beginPass(0, emptyFloats, emptyInts, 1_000L, 900L)
                scope.setFloat("uSize", 100f, 200f)
                scope.setInt("uMode", 1)
                scope.setColor("uTint", Color(0xFF00FF00))
                assertTrue(scope.endPass())
                assertNotNull(
                    "createRuntimeShaderEffect must succeed on API $sdk",
                    backend.buildRuntimeRenderEffect("content"),
                )
                val paint = Paint()
                assertTrue(backend.bindToPaint(paint))
                assertNotNull(paint.shader)
            }
            sdk >= 31 -> {
                assertTrue("API $sdk must resolve Blur31Backend", backend is Blur31Backend)
                assertFalse(backend.supportsAgsl)
                assertTrue(backend.supportsBlurFallback)

                // Exercises android.graphics.RenderEffect.createBlurEffect linkage (API 31+).
                assertNotNull("quantized blur must resolve on API $sdk", backend.resolveBlurEffect(12.5f))
                assertNull("AGSL build must be unavailable on API $sdk", backend.buildRuntimeRenderEffect("content"))

                // Scope setters are safe no-ops (frame 0 dirty push, frame 1 clean).
                val scope = WeftUniformScopeImpl(backend, 1e-4f)
                scope.beginPass(0, emptyFloats, emptyInts, 1_000L, 900L)
                scope.setFloat("uSize", 100f, 200f)
                assertTrue("frame 0 is always the initial dirty push", scope.endPass())
                scope.beginPass(1, emptyFloats, emptyInts, 2_000L, 1_900L)
                scope.setFloat("uSize", 100f, 200f)
                assertFalse(scope.endPass())
            }
            else -> {
                assertTrue("API $sdk must resolve NoOpCompatBackend", backend is NoOpCompatBackend)
                assertFalse(backend.supportsAgsl)
                assertFalse(backend.supportsBlurFallback)

                val scope = WeftUniformScopeImpl(backend, 1e-4f)
                scope.beginPass(0, emptyFloats, emptyInts, 1_000L, 900L)
                scope.setFloat("uSize", 100f, 200f) // safe no-op on API 26-30
                assertTrue("frame 0 is always the initial dirty push", scope.endPass())
                scope.beginPass(1, emptyFloats, emptyInts, 2_000L, 1_900L)
                scope.setFloat("uSize", 100f, 200f)
                assertFalse(scope.endPass())
                assertNull(backend.buildRuntimeRenderEffect("content"))
                assertNull(backend.resolveBlurEffect(12.5f))
            }
        }

        // --- 2) Public modifier factories construct across ALL SDKs (no platform types) ---
        val reader = FakeSlotReader()
        val effectModifier: Modifier = Modifier.weftShaderEffect(
            reader = reader,
            agslSource = agslSource,
            inputShaderName = "content",
            enabled = true,
        ) {
            setFloat("uSize", widthPx, heightPx)
        }
        val drawModifier: Modifier = Modifier.weftShaderDraw(
            reader = reader,
            agslSource = agslSource,
            enabled = true,
        ) {
            setFloat("uSize", widthPx, heightPx)
        }
        assertTrue(effectModifier != Modifier)
        assertTrue(drawModifier != Modifier)

        // --- 3) Node construction must not link RuntimeShader/RenderEffect on ANY SDK ---
        val effectNode = WeftShaderEffectNode(
            reader, agslSource, "content", true, 1e-4f, null, null,
        ) { setFloat("uSize", widthPx, heightPx) }
        val drawNode = WeftShaderDrawNode(reader, agslSource, true, null, null) {
            setFloat("uSize", widthPx, heightPx)
        }
        assertEquals("fresh node claims nothing", 0L, effectNode.claimEpoch)
        assertEquals("fresh node claims nothing", 0L, drawNode.claimEpoch)
        assertEquals(0L, effectNode.lastClaimFrameNanos)
        assertEquals(0L, drawNode.lastClaimFrameNanos)
    }
}
