# Architecture Specification: `Modifier.weftShader`, `WeftBitmapTexture` & `WeftClaimGate`

| Field | Value |
| :--- | :--- |
| **Status** | Proposed Architecture & Implementation Spec (Workstream 2) |
| **Target Modules** | `dev.weft:weft-compose`, `dev.weft:weft-core` (`byteView(slot)`) |
| **Companion Spec** | `RFC-weft-layer.md` (shares `WeftSlotSource`, `WeftFrameHub`, `WeftBlurCache`, `WeftIdlePolicy`) |
| **First Production Consumer** | Streamify (`LiquidGlass`, `SovereignGpuVisualizer` / `FftDataTexture`, `AppleMusicMeshBackdrop` / `layerBackdrop`) |
| **Hardware Baseline** | Vivo V2336 (Snapdragon 4 Gen 2, Adreno 613, Android 16 / API 36, 120 Hz) |
| **API Compatibility Matrix** | API 33+ (AGSL `RuntimeShader` + `setInputBuffer`), API 31–32 (`RenderEffect` Blur), API 26–30 (Safe fallback, $0$ `VerifyError`) |
| **Primary Invariants** | $0$ recompositions, $0$ `FloatArray`/`ByteArray` staging, $0\text{ B/frame}$ steady-state & draw-mode hot path, $0$ redundant GPU uploads or FBO re-records |

---

## 1. Executive Verdict & Four Critical AOSP / Skia Catches

A first-principles audit of AOSP HWUI (`RuntimeShader.cpp`, `RenderEffect.cpp`, `BitmapShader.java`, `Bitmap.cpp`) and ART class verification exposes **four non-obvious platform traps** that break naive AGSL and texture-upload implementations on Android 13–16:

1. **Catch #1 — `RenderEffect.createRuntimeShaderEffect` Snapshots Uniforms Immutably (AOSP Reality):**
   On Android 13–16 (API 33–36), `RenderEffect.createRuntimeShaderEffect(shader, inputName)` builds an immutable `SkImageFilters::RuntimeShader` that **copies `RuntimeShader`'s current uniform byte buffer (`mUniforms`) and child shader pointers at call time**. Mutating `shader.setFloatUniform(...)` *after* wrapping **never propagates** to an existing `RenderEffect`, and both Compose `GraphicsLayer.renderEffect` (`!=`) and HWUI `RenderProperties::setRenderEffect` (`==`) skip identical references.
   - **Solution — Split into Two Purpose-Built Modes + Cursor Dirty Tracking:**
     - **Direct Draw Mode (`Modifier.weftShaderDraw` — Visualizer, Mesh Backdrop):** Holds one `RuntimeShader` on one pre-allocated `android.graphics.Paint` inside a `DrawModifierNode`. Calling `setFloatUniform` + `invalidateDraw()` snapshots uniforms inside C++ DisplayList recording with **strictly $0\text{ B/frame}$ JVM allocation even on active 120 Hz frames**.
     - **RenderEffect Mode (`Modifier.weftShaderEffect` — Liquid Glass):** Uses a `LayoutModifierNode` + explicit `GraphicsLayer` (`placeWithLayer(0, 0, layer)` from Workstream 1) paired with a **zero-allocation, cursor-indexed flat-array epsilon dirty tracker**. On idle/unchanged frames, $0$ `RenderEffect` objects are created and `invalidateLayer()` is skipped (**$0\text{ B/frame}$, $0$ GPU work**). Only when at least one uniform moves beyond $\epsilon$ (or a bound texture's `frameStamp` advances) does the node call `createRuntimeShaderEffect(shader, inputName)` (~48 B short-lived wrapper).

2. **Catch #2 — Single-Buffer `Bitmap.copyPixelsFromBuffer` + `BitmapShader` Races RenderThread & Caches Stale `SkImage`:**
   Calling `bitmap.copyPixelsFromBuffer(buf)` on the UI thread mutates the backing pixel buffer while HWUI's asynchronous RenderThread / Adreno 613 may still be uploading the previous frame's `SkPixelRef`—causing torn FFT frames or hidden copy-on-write stalls. Worse, `BitmapShader` caches its native `SkShader*` (`mNativeInstance`) and `RuntimeShader.setInputShader` / `setInputBuffer` captures that `SkShader*` at bind time, so mutating a single `Bitmap` without refreshing the shader binding silently freezes on frame $0$ across Android 13–15.
   - **Solution — Ping-Pong Dual `Bitmap`/`BitmapShader` Pair (`WeftBitmapTexture`):** Pre-allocate **2** tiny `Bitmap` + `BitmapShader` instances ($2 \times 4\text{ KB} = 8\text{ KB}$ for $1024 \times 1$ `ARGB_8888`). Upload into `back = front xor 1`, bump native `BitmapShader` invalidation via a static identity `setLocalMatrix(IDENTITY_MATRIX)` (zero alloc), flip `front = back`, and re-bind `setInputBuffer(name, texture.activeShader)` (pointer swap, $0\text{ B}$). Result: **zero UI$\leftrightarrow$RenderThread contention, guaranteed fresh GPU texture upload, $0\text{ B/frame}$ allocation.**

3. **Catch #3 — sRGB Gamma Distortion, Premultiplication & ARM64 `0xAABBGGRR` Byte Order:**
   Default `Bitmap.createBitmap(w, h, ARGB_8888)` tags the texture as **sRGB + premultiplied**, causing AGSL `shader.eval(coord)` via `setInputShader` to apply nonlinear sRGB$\rightarrow$linear gamma curves to raw FFT magnitudes ($0.5 \rightarrow 0.214$) and corrupting channels when `alpha < 255`.
   - **Solution:** Introduce `WeftTextureColorMode.DATA_RAW` vs `COLOR_SRGB`. For `DATA_RAW`, allocate the bitmap with `ColorSpace.Named.LINEAR_SRGB` (API 26+) and bind via Android 13's **`RuntimeShader.setInputBuffer(name, bitmapShader)`**, which explicitly bypasses color-space conversion and alpha premultiplication in Skia. Document the little-endian ARM64 `ARGB_8888` memory layout (`[R, G, B, A]` bytes = `0xAABBGGRR` packed `Int`).

4. **Catch #4 — ART Class Verification Failures on API 26–32:**
   Any class containing a field, signature, or direct bytecode reference to `android.graphics.RuntimeShader` (API 33) or `android.graphics.RenderEffect` (API 31) triggers ART soft-verification failures or `NoClassDefFoundError` on older devices—even behind `if (Build.VERSION.SDK_INT >= 33)`.
   - **Solution:** `WeftShaderEffectNode`, `WeftShaderDrawNode`, and public `WeftUniformScope` **never mention `RuntimeShader` or `RenderEffect`** in any field or signature. All platform calls live behind an internal `WeftShaderBackend` interface implemented by strictly isolated classes (`Agsl33Backend` `@RequiresApi(33)`, `Blur31Backend` `@RequiresApi(31)`, `NoOpCompatBackend`). Consumers never write `Agsl33Isolated` boilerplate again.

---

## 2. `Modifier.weftShader` Dual-Mode Architecture

### 2.1 Mode Comparison & Routing Matrix

| Capability | `Modifier.weftShaderEffect` (RenderEffect Mode) | `Modifier.weftShaderDraw` (Direct Draw Mode) |
| :--- | :--- | :--- |
| **Compose Node Type** | `LayoutModifierNode` + explicit `GraphicsLayer` | `DrawModifierNode` + pre-allocated `Paint` |
| **Samples Child Subtree (`"content"`)?** | **Yes** (`createRuntimeShaderEffect(shader, inputName)`) | No (procedural / data-texture surface draw) |
| **Invalidation Call** | `invalidateLayer()` (only when dirty) | `invalidateDraw()` (only when new slot claimed) |
| **Steady-State / Idle Alloc** | **$0\text{ B/frame}$** ($0$ `RenderEffect` wrap) | **$0\text{ B/frame}$** |
| **Active 120 Hz Frame Alloc** | ~48 B minimal wrapper (only when $\Delta > \epsilon$) | **$0\text{ B/frame}$** (mutates `RuntimeShader` in place) |
| **API 31–32 Path** | `Blur31Backend` via `WeftBlurCache` | `fallbackDraw` (2D Canvas) |
| **API 26–30 Path** | `NoOpCompatBackend` (no crash) | `fallbackDraw` (2D Canvas) |
| **Primary Streamify Call Sites** | `LiquidGlass`, `Modifier.streamifyGlass` | `SovereignGpuVisualizer`, `AppleMusicMeshBackdrop`, `AmbientThemeGlow` |

### 2.2 API Isolation Class Topology

```text
Public API (Safe on API 26..36 — ZERO android.graphics.RuntimeShader / RenderEffect refs)
  ├── Modifier.weftShaderEffect(...)  ──► WeftShaderEffectNode (LayoutModifierNode)
  ├── Modifier.weftShaderDraw(...)    ──► WeftShaderDrawNode   (DrawModifierNode)
  └── WeftUniformScope                ──► UniformDirtyTracker  (flat FloatArray/IntArray/LongArray)
                                               │
                                               ▼ (Build.VERSION.SDK_INT dispatch in factory)
Isolated Platform Backends (Never loaded by ClassLoader below target API)
  ├── @RequiresApi(33) internal class Agsl33Backend   [RuntimeShader, createRuntimeShaderEffect, setInputBuffer/Shader]
  ├── @RequiresApi(31) internal class Blur31Backend   [WeftBlurCache -> RenderEffect.createBlurEffect]
  └── internal object NoOpCompatBackend               [Zero-cost fallback for API < 31]
```

### 2.3 Zero-Allocation Cursor-Indexed `UniformDirtyTracker` & `WeftUniformScope`

To avoid `HashMap<String, Float>`, `vararg FloatArray` boxing, and redundant JNI calls, `WeftUniformScope` provides explicit 1/2/3/4-argument primitive setters backed by node-owned flat arrays (`FloatArray(64)`, `IntArray(16)`, `LongArray(8)` for texture `frameStamp`s). Because shader call sites invoke setters in a fixed order per frame, each setter compares against `cache[cursor]` in $O(1)$ with zero allocation.

```kotlin
package dev.weft.compose.shader

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.toArgb
import dev.weft.compose.texture.WeftBitmapTexture
import java.nio.FloatBuffer
import java.nio.IntBuffer
import kotlin.math.abs

/**
 * Zero-allocation uniform binding receiver passed to [Modifier.weftShaderEffect] and
 * [Modifier.weftShaderDraw].
 *
 * Exposes ZERO API 31/33 Android framework types (`RuntimeShader`, `RenderEffect`) in its
 * signatures so call sites remain 100% ART-verification safe down to API 26.
 */
public interface WeftUniformScope {
    // --- Slot Data Views (pre-mapped DirectByteBuffers; indexed reads only) ---
    public val floats: FloatBuffer
    public val ints: IntBuffer
    public val slotIndex: Int

    public fun floatAt(index: Int): Float = floats.get(index)
    public fun intAt(index: Int): Int = ints.get(index)

    // --- Unboxed Timing & Geometry ---
    public val frameTimeNanos: Long
    public val prodTimestampNs: Long
    public val ageSeconds: Float
    public val widthPx: Float
    public val heightPx: Float
    public val density: Float

    // --- Zero-Alloc Scalar & Vector Uniform Setters (no vararg FloatArray!) ---
    public fun setFloat(name: String, v0: Float)
    public fun setFloat(name: String, v0: Float, v1: Float)
    public fun setFloat(name: String, v0: Float, v1: Float, v2: Float)
    public fun setFloat(name: String, v0: Float, v1: Float, v2: Float, v3: Float)

    public fun setInt(name: String, v0: Int)
    public fun setInt(name: String, v0: Int, v1: Int)
    public fun setColor(name: String, color: Color)

    /**
     * Binds a [WeftBitmapTexture] as a RAW non-color data buffer (`RuntimeShader.setInputBuffer`
     * on API 33+, bypassing sRGB gamma and alpha premultiplication).
     */
    public fun setInputBuffer(name: String, texture: WeftBitmapTexture)

    /**
     * Binds a [WeftBitmapTexture] as a color-managed image shader (`RuntimeShader.setInputShader`).
     */
    public fun setInputShader(name: String, texture: WeftBitmapTexture)

    /** Forces RenderEffect re-wrap on this frame regardless of epsilon diff. */
    public fun markDirty()
}

/**
 * Extended receiver for [Modifier.weftShaderEffect] allowing layer clipping/alpha alongside AGSL.
 */
public interface WeftShaderEffectScope : WeftUniformScope {
    public var alpha: Float
    public var clip: Boolean
    public var shape: Shape
}

/**
 * Extended receiver for API 31-32 fallback blur configuration in [Modifier.weftShaderEffect].
 */
public interface WeftBlurFallbackScope {
    public val floats: FloatBuffer
    public val ints: IntBuffer
    public val widthPx: Float
    public val heightPx: Float
    public val density: Float

    public fun floatAt(index: Int): Float = floats.get(index)
    public fun intAt(index: Int): Int = ints.get(index)

    /** Desired Gaussian blur radius in pixels (quantized via WeftBlurCache; < 0.5f -> null). */
    public var blurRadiusPx: Float
    public var alpha: Float
    public var clip: Boolean
    public var shape: Shape
}
```

### 2.4 Isolated Platform Backends (`Agsl33Backend` & `Blur31Backend`)

```kotlin
package dev.weft.compose.shader

import android.graphics.Paint
import android.graphics.RenderEffect as AndroidRenderEffect
import android.graphics.RuntimeShader
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.ui.graphics.RenderEffect as ComposeRenderEffect
import androidx.compose.ui.graphics.asComposeRenderEffect
import dev.weft.compose.WeftBlurCache
import dev.weft.compose.texture.WeftBitmapTexture

internal interface WeftShaderBackend {
    val supportsAgsl: Boolean
    val supportsBlurFallback: Boolean

    fun setFloat1(name: String, v0: Float) {}
    fun setFloat2(name: String, v0: Float, v1: Float) {}
    fun setFloat3(name: String, v0: Float, v1: Float, v2: Float) {}
    fun setFloat4(name: String, v0: Float, v1: Float, v2: Float, v3: Float) {}
    fun setInt1(name: String, v0: Int) {}
    fun setInt2(name: String, v0: Int, v1: Int) {}
    fun setColorArgb(name: String, argb: Int) {}
    fun setInputBuffer(name: String, texture: WeftBitmapTexture) {}
    fun setInputShader(name: String, texture: WeftBitmapTexture) {}

    /** Builds a fresh Compose RenderEffect snapshot (called ONLY when UniformDirtyTracker is dirty). */
    fun buildRuntimeRenderEffect(inputShaderName: String): ComposeRenderEffect? = null

    /** Binds compiled RuntimeShader once to a reusable Paint for DrawModifierNode mode. */
    fun bindToPaint(paint: Paint): Boolean = false

    /** API 31-32 quantized blur fallback (0 B after warmup). */
    fun resolveBlurEffect(blurCache: WeftBlurCache, radiusPx: Float): ComposeRenderEffect? = null
}

internal object WeftShaderBackendFactory {
    fun create(agslSource: String): WeftShaderBackend = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> Agsl33Backend(agslSource)
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> Blur31Backend
        else -> NoOpCompatBackend
    }
}

/**
 * STRICT ISOLATION: Only class in weft-compose referencing android.graphics.RuntimeShader.
 * Never class-loaded on API < 33.
 */
@RequiresApi(Build.VERSION_CODES.TIRAMISU)
internal class Agsl33Backend(agslSource: String) : WeftShaderBackend {
    override val supportsAgsl: Boolean = true
    override val supportsBlurFallback: Boolean = false

    // Compiled once per node/holder lifetime; never recompiled on uniform updates.
    private val shader: RuntimeShader = RuntimeShader(agslSource)

    override fun setFloat1(name: String, v0: Float) = shader.setFloatUniform(name, v0)
    override fun setFloat2(name: String, v0: Float, v1: Float) = shader.setFloatUniform(name, v0, v1)
    override fun setFloat3(name: String, v0: Float, v1: Float, v2: Float) =
        shader.setFloatUniform(name, v0, v1, v2)
    override fun setFloat4(name: String, v0: Float, v1: Float, v2: Float, v3: Float) =
        shader.setFloatUniform(name, v0, v1, v2, v3)

    override fun setInt1(name: String, v0: Int) = shader.setIntUniform(name, v0)
    override fun setInt2(name: String, v0: Int, v1: Int) = shader.setIntUniform(name, v0, v1)
    override fun setColorArgb(name: String, argb: Int) = shader.setColorUniform(name, argb)

    override fun setInputBuffer(name: String, texture: WeftBitmapTexture) {
        shader.setInputBuffer(name, texture.bitmapShader)
    }

    override fun setInputShader(name: String, texture: WeftBitmapTexture) {
        shader.setInputShader(name, texture.bitmapShader)
    }

    override fun buildRuntimeRenderEffect(inputShaderName: String): ComposeRenderEffect {
        // Required by AOSP: createRuntimeShaderEffect snapshots mUniforms + mChildren into SkImageFilter.
        // Only invoked when UniformDirtyTracker confirms a delta > epsilon or texture stamp bump.
        return AndroidRenderEffect
            .createRuntimeShaderEffect(shader, inputShaderName)
            .asComposeRenderEffect()
    }

    override fun bindToPaint(paint: Paint): Boolean {
        paint.shader = shader
        return true
    }
}

/**
 * STRICT ISOLATION: API 31-32 hardware blur path. Never class-loaded on API < 31.
 */
@RequiresApi(Build.VERSION_CODES.S)
internal object Blur31Backend : WeftShaderBackend {
    override val supportsAgsl: Boolean = false
    override val supportsBlurFallback: Boolean = true

    override fun resolveBlurEffect(blurCache: WeftBlurCache, radiusPx: Float): ComposeRenderEffect? {
        return blurCache.getOrNull(radiusPx)
    }
}

internal object NoOpCompatBackend : WeftShaderBackend {
    override val supportsAgsl: Boolean = false
    override val supportsBlurFallback: Boolean = false
}
```

### 2.5 Flat-Array Cursor Dirty Tracker (`WeftUniformScopeImpl`)

```kotlin
package dev.weft.compose.shader

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.toArgb
import dev.weft.compose.texture.WeftBitmapTexture
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.IntBuffer
import kotlin.math.abs

/**
 * Tracks uniform deltas in flat primitive arrays with O(1) cursor indexing (0 B/frame).
 * Automatically expands arrays only once during frame-0 warmup if a shader binds > 64 floats.
 */
internal class WeftUniformScopeImpl(
    private val backend: WeftShaderBackend,
    private val epsilon: Float = 1e-4f,
) : WeftShaderEffectScope {

    private var floatCache = FloatArray(64)
    private var intCache = IntArray(16)
    private var texStampCache = LongArray(8) { Long.MIN_VALUE }

    private var floatCursor = 0
    private var intCursor = 0
    private var texCursor = 0
    private var lastFloatCount = -1
    private var lastIntCount = -1
    private var lastTexCount = -1

    internal var uniformsDirty: Boolean = true
        private set
    internal var layerPropsDirty: Boolean = false
        private set

    override var floats: FloatBuffer = EMPTY_FLOAT
        private set
    override var ints: IntBuffer = EMPTY_INT
        private set
    override var slotIndex: Int = -1
        private set
    override var frameTimeNanos: Long = 0L
        private set
    override var prodTimestampNs: Long = 0L
        private set
    override var ageSeconds: Float = 0f
        private set
    override var widthPx: Float = 0f
        private set
    override var heightPx: Float = 0f
        private set
    override var density: Float = 1f
        private set

    private var _alpha: Float = 1f
    private var _clip: Boolean = false
    private var _shape: Shape = RectangleShape

    override var alpha: Float
        get() = _alpha
        set(value) {
            if (abs(value - _alpha) > epsilon) {
                _alpha = value
                layerPropsDirty = true
            }
        }

    override var clip: Boolean
        get() = _clip
        set(value) {
            if (value != _clip) {
                _clip = value
                layerPropsDirty = true
            }
        }

    override var shape: Shape
        get() = _shape
        set(value) {
            if (value !== _shape) {
                _shape = value
                layerPropsDirty = true
            }
        }

    fun updateGeometry(w: Float, h: Float, d: Float) {
        if (w != widthPx || h != heightPx || d != density) {
            widthPx = w
            heightPx = h
            density = d
            forceNextDirty()
        }
    }

    fun forceNextDirty() {
        lastFloatCount = -1 // Forces full uniform push & RenderEffect rebuild on next pass
    }

    fun beginPass(
        slot: Int,
        floatBuf: FloatBuffer,
        intBuf: IntBuffer,
        frameNanos: Long,
        prodTsNs: Long,
    ) {
        slotIndex = slot
        floats = floatBuf
        ints = intBuf
        frameTimeNanos = frameNanos
        prodTimestampNs = prodTsNs
        val delta = if (prodTsNs > 0L && frameNanos > prodTsNs) frameNanos - prodTsNs else 0L
        ageSeconds = delta * 1e-9f

        floatCursor = 0
        intCursor = 0
        texCursor = 0
        uniformsDirty = (lastFloatCount < 0)
        layerPropsDirty = false
    }

    fun endPass(): Boolean {
        if (floatCursor != lastFloatCount || intCursor != lastIntCount || texCursor != lastTexCount) {
            uniformsDirty = true
            lastFloatCount = floatCursor
            lastIntCount = intCursor
            lastTexCount = texCursor
        }
        return uniformsDirty
    }

    override fun markDirty() {
        uniformsDirty = true
    }

    private fun checkFloat(v: Float): Boolean {
        val i = floatCursor++
        if (i >= floatCache.size) floatCache = floatCache.copyOf(floatCache.size * 2)
        val changed = (lastFloatCount < 0) || abs(v - floatCache[i]) > epsilon
        if (changed) {
            floatCache[i] = v
            uniformsDirty = true
        }
        return changed
    }

    private fun checkInt(v: Int): Boolean {
        val i = intCursor++
        if (i >= intCache.size) intCache = intCache.copyOf(intCache.size * 2)
        val changed = (lastIntCount < 0) || (v != intCache[i])
        if (changed) {
            intCache[i] = v
            uniformsDirty = true
        }
        return changed
    }

    private fun checkTexStamp(stamp: Long): Boolean {
        val i = texCursor++
        if (i >= texStampCache.size) {
            val oldSize = texStampCache.size
            texStampCache = texStampCache.copyOf(oldSize * 2)
            for (k in oldSize until texStampCache.size) texStampCache[k] = Long.MIN_VALUE
        }
        val changed = (lastTexCount < 0) || (stamp != texStampCache[i])
        if (changed) {
            texStampCache[i] = stamp
            uniformsDirty = true
        }
        return changed
    }

    override fun setFloat(name: String, v0: Float) {
        if (checkFloat(v0)) backend.setFloat1(name, v0)
    }

    override fun setFloat(name: String, v0: Float, v1: Float) {
        val c0 = checkFloat(v0)
        val c1 = checkFloat(v1)
        if (c0 || c1) backend.setFloat2(name, v0, v1)
    }

    override fun setFloat(name: String, v0: Float, v1: Float, v2: Float) {
        val c0 = checkFloat(v0)
        val c1 = checkFloat(v1)
        val c2 = checkFloat(v2)
        if (c0 || c1 || c2) backend.setFloat3(name, v0, v1, v2)
    }

    override fun setFloat(name: String, v0: Float, v1: Float, v2: Float, v3: Float) {
        val c0 = checkFloat(v0)
        val c1 = checkFloat(v1)
        val c2 = checkFloat(v2)
        val c3 = checkFloat(v3)
        if (c0 || c1 || c2 || c3) backend.setFloat4(name, v0, v1, v2, v3)
    }

    override fun setInt(name: String, v0: Int) {
        if (checkInt(v0)) backend.setInt1(name, v0)
    }

    override fun setInt(name: String, v0: Int, v1: Int) {
        val c0 = checkInt(v0)
        val c1 = checkInt(v1)
        if (c0 || c1) backend.setInt2(name, v0, v1)
    }

    override fun setColor(name: String, color: Color) {
        val argb = color.toArgb()
        if (checkInt(argb)) backend.setColorArgb(name, argb)
    }

    override fun setInputBuffer(name: String, texture: WeftBitmapTexture) {
        if (checkTexStamp(texture.frameStamp)) backend.setInputBuffer(name, texture)
    }

    override fun setInputShader(name: String, texture: WeftBitmapTexture) {
        if (checkTexStamp(texture.frameStamp)) backend.setInputShader(name, texture)
    }

    private companion object {
        val EMPTY_BYTES: ByteBuffer = ByteBuffer.allocateDirect(4).order(ByteOrder.nativeOrder())
        val EMPTY_FLOAT: FloatBuffer = EMPTY_BYTES.asFloatBuffer()
        val EMPTY_INT: IntBuffer = EMPTY_BYTES.asIntBuffer()
    }
}
```

### 2.6 Public Modifiers (`weftShaderEffect` & `weftShaderDraw`)

```kotlin
// 1. RenderEffect Mode (LayoutModifierNode + explicit GraphicsLayer — Liquid Glass, Refraction, Blur)
public fun Modifier.weftShaderEffect(
    reader: WeftSlotReader,
    agslSource: String,
    inputShaderName: String = "content",
    enabled: Boolean = true,
    uniformEpsilon: Float = 1e-4f,
    idlePolicy: WeftIdlePolicy = WeftIdlePolicy.Continuous,
    blurCache: WeftBlurCache? = null,
    freshnessRing: FreshnessRing? = null,
    onBlurFallback: (WeftBlurFallbackScope.() -> Unit)? = null,
    onUniforms: WeftShaderEffectScope.() -> Unit,
): Modifier

// Hub-backed overload for multi-glass surfaces sharing 1 WeftSlotReader + 1 Choreographer
public fun Modifier.weftShaderEffect(
    hub: WeftFrameHub,
    agslSource: String,
    inputShaderName: String = "content",
    enabled: Boolean = true,
    uniformEpsilon: Float = 1e-4f,
    blurCache: WeftBlurCache? = null,
    onBlurFallback: (WeftBlurFallbackScope.() -> Unit)? = null,
    onUniforms: WeftShaderEffectScope.() -> Unit,
): Modifier

// 2. Direct Draw Mode (DrawModifierNode + reusable Paint — Audio Visualizer, Mesh Backdrop, Ambient Glow)
public fun Modifier.weftShaderDraw(
    reader: WeftSlotReader,
    agslSource: String,
    enabled: Boolean = true,
    idlePolicy: WeftIdlePolicy = WeftIdlePolicy.Continuous,
    freshnessRing: FreshnessRing? = null,
    onFallbackDraw: ((Canvas, FloatBuffer, IntBuffer, Float, Float) -> Unit)? = null,
    onUniforms: WeftUniformScope.() -> Unit,
): Modifier
```

**Execution Rules in `WeftShaderEffectNode` (`shouldAutoInvalidate = false`):**
1. Compiles `Agsl33Backend(agslSource)` **once** in `onAttach()` (or re-compiles only if `agslSource` string changes in `update()`).
2. In `doFrame(frameTimeNanos)`:
   - Calls `reader.claimNext(activeSlot)`. If `< 0`, returns immediately ($0$ work, $0$ `invalidateLayer()`).
   - **API 33+:** Runs `scope.beginPass(...) -> scope.onUniforms() -> val dirty = scope.endPass()`.
     - If `dirty`: calls `ownedLayer.renderEffect = backend.buildRuntimeRenderEffect(inputShaderName)`.
     - If `dirty || scope.layerPropsDirty`: syncs `alpha`/`clip`/`shape` and calls `invalidateLayer()`.
     - If neither changed: **skips `buildRuntimeRenderEffect()` AND skips `invalidateLayer()`** ($0\text{ B}$, $0$ GPU work!).
   - **API 31–32:** Invokes `onBlurFallback`, resolves `nextEffect = backend.resolveBlurEffect(blurCache, blurScope.blurRadiusPx)` (cached by quantized 0.5 px bucket), assigns `ownedLayer.renderEffect` ONLY if `nextEffect !== lastEffect`, and calls `invalidateLayer()` only on change.
   - **API < 31:** No-op (never loads `Agsl33Backend` or `Blur31Backend`).

**Execution Rules in `WeftShaderDrawNode` (`shouldAutoInvalidate = false`):**
1. Allocates **one** `private val paint = android.graphics.Paint()` at node creation and calls `backend.bindToPaint(paint)` once in `onAttach()`.
2. In `doFrame(frameTimeNanos)`: claims slot; if `>= 0`, runs `scope.beginPass(...) -> scope.onUniforms() -> scope.endPass()` (mutating `RuntimeShader` uniforms & `setInputBuffer` directly on `paint.shader` with **$0\text{ B}$ allocated**) and calls `invalidateDraw()`.
3. In `ContentDrawScope.draw()`:
   - If `backend.supportsAgsl`: calls `drawContext.canvas.nativeCanvas.drawRect(0f, 0f, size.width, size.height, paint)` — **strictly $0\text{ B/frame}$, zero `ShaderBrush` wrapper, zero offscreen FBO**.
   - Else if `onFallbackDraw != null`: calls `onFallbackDraw(drawContext.canvas.nativeCanvas, floats, ints, size.width, size.height)`.

---

## 3. Zero-Copy `WeftBitmapTexture` & `weft-core` `byteView(slot)`

### 3.1 `weft-core` Addition: `WeftSlotReader.byteView(slot: Int)`

Add pre-mapped direct `ByteBuffer` views alongside `floatView` and `intView` in `android/weft-core/src/main/kotlin/dev/weft/WeftSlotChannel.kt`:

```kotlin
// Inside WeftSlotReader (initialized ONCE at reader construction — 0 B/frame):
private val byteViews: Array<ByteBuffer> = Array(slotCount) { slot ->
    channel.rawSlotBuffer(slot)
        .duplicate()
        .order(ByteOrder.nativeOrder())
}

/**
 * Returns a pre-mapped native-order direct [ByteBuffer] backed directly by slot [slot]'s
 * native C11 memory arena.
 *
 * Each [WeftSlotReader] owns independent duplicate view instances, so mutating `position`/`limit`
 * (e.g., for `Bitmap.copyPixelsFromBuffer`) never races with other readers.
 * Do NOT retain references across `releaseSlot(slot)`.
 */
public fun byteView(slot: Int): ByteBuffer = byteViews[slot]
```

**Pixel Layout & Endianness Contract (Little-Endian ARM64):**

| `Bitmap.Config` | Bytes / Pixel | Memory Byte Order (`ByteBuffer`) | Packed `Int` (`IntBuffer`, Little-Endian) | Recommended Use |
| :--- | :---: | :--- | :--- | :--- |
| **`ARGB_8888`** | $4$ | `[R, G, B, A]` | `(A shl 24) or (B shl 16) or (G shl 8) or R` (`0xAABBGGRR`) | 4-channel FFT / peak / velocity / phase LUT ($1024 \times 1 = 4\text{ KB}$) |
| **`ALPHA_8`** | $1$ | `[A]` | 4 packed pixels per `Int` | Single-channel spectrum / mask ($1024 \times 1 = 1\text{ KB}$) |
| **`RGB_565`** | $2$ | `[lo, hi]` (`R5G6B5`) | 2 pixels per `Int` | Compact color gradient LUT |

> **Warning for Producers:** Android's `Bitmap.copyPixelsFromBuffer` for `ARGB_8888` expects **RGBA byte order (`0xAABBGGRR` on ARM64)**, NOT Android's `Color.argb` (`0xAARRGGBB`)! Producers packing 4 spectrum metrics per bin into `IntBuffer` MUST pack `R` in bits `0..7`, `G` in `8..15`, `B` in `16..23`, and `A` in `24..31`.

### 3.2 Ping-Pong `WeftBitmapTexture` Reference Implementation

```kotlin
package dev.weft.compose.texture

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.ColorSpace
import android.graphics.Matrix
import android.graphics.Shader
import android.os.Build
import dev.weft.WeftSlotReader
import java.nio.ByteBuffer

public enum class WeftTextureColorMode {
    /** Raw non-color data (FFT bins, LUTs): LINEAR_SRGB bitmap; bind via setInputBuffer() on API 33+. */
    DATA_RAW,
    /** Standard display color pixels: sRGB bitmap; bind via setInputShader(). */
    COLOR_SRGB,
}

/**
 * Zero-copy, ping-ponged DirectByteBuffer -> Bitmap -> BitmapShader bridge.
 *
 * Pre-allocates 2 Bitmaps and 2 BitmapShaders at init (e.g., 8 KB total for 1024x1 ARGB_8888):
 * - Eliminates UI-thread vs RenderThread pixel buffer races and Skia copy-on-write stalls.
 * - Forces BitmapShader native SkImage refresh via static identity Matrix (0 B allocated),
 *   preventing stale SkImage / mGenerationId caching across Android 13-16.
 * - Supports both standalone pull (`uploadIfNew(reader)`) and coordinated hub push (`uploadSlot(...)`).
 */
public class WeftBitmapTexture(
    public val width: Int,
    public val height: Int,
    public val config: Bitmap.Config = Bitmap.Config.ARGB_8888,
    public val colorMode: WeftTextureColorMode = WeftTextureColorMode.DATA_RAW,
    tileX: Shader.TileMode = Shader.TileMode.CLAMP,
    tileY: Shader.TileMode = Shader.TileMode.CLAMP,
) : AutoCloseable {

    init {
        require(width > 0 && height > 0) { "Texture dimensions must be positive: ${width}x${height}" }
    }

    public val bytesPerPixel: Int = when (config) {
        Bitmap.Config.ALPHA_8 -> 1
        Bitmap.Config.RGB_565 -> 2
        Bitmap.Config.ARGB_8888 -> 4
        else -> throw IllegalArgumentException("Unsupported WeftBitmapTexture config: $config")
    }

    public val expectedByteCount: Int = width * height * bytesPerPixel

    private val bitmaps: Array<Bitmap> = Array(2) { createBackingBitmap(width, height, config, colorMode) }
    private val shaders: Array<BitmapShader> = Array(2) { i ->
        BitmapShader(bitmaps[i], tileX, tileY)
    }

    private var frontIndex: Int = 0
    private var activeSlot: Int = -1
    private var lastReader: WeftSlotReader? = null
    private var lastUploadedEpoch: Long = -1L
    private var closed: Boolean = false

    /** Monotonic upload counter; advances ONLY when new pixel data was copied into the GPU texture. */
    public var frameStamp: Long = 0L
        private set

    /** Currently active front Bitmap (safe for RenderThread / Canvas sampling). */
    public val bitmap: Bitmap
        get() = bitmaps[frontIndex]

    /** Currently active front BitmapShader (pass to RuntimeShader.setInputBuffer / setInputShader). */
    public val bitmapShader: BitmapShader
        get() = shaders[frontIndex]

    /**
     * Standalone pull mode: claims next slot from [reader] and uploads directly from its
     * pre-mapped direct [ByteBuffer] into the back [Bitmap], swapping front/back atomically.
     *
     * Returns `true` if a new slot was claimed and uploaded, `false` if no new slot was available
     * (0 copies, 0 GPU uploads, frameStamp unchanged).
     */
    public fun uploadIfNew(
        reader: WeftSlotReader,
        byteOffset: Int = 0,
    ): Boolean {
        check(!closed) { "WeftBitmapTexture is closed" }
        if (lastReader != null && lastReader !== reader) {
            releaseActiveSlot()
        }
        lastReader = reader

        val nextSlot = reader.claimNext(activeSlot)
        if (nextSlot < 0) return false
        activeSlot = nextSlot

        val buf = reader.byteView(nextSlot)
        uploadDirectBuffer(buf, byteOffset)
        return true
    }

    /**
     * Coordinated push mode: uploads from a slot already claimed by [WeftFrameHub] or
     * [WeftShaderDrawNode], gated by monotonic [epoch] so duplicate calls on the same frame no-op.
     */
    public fun uploadSlot(
        epoch: Long,
        buf: ByteBuffer,
        byteOffset: Int = 0,
    ): Boolean {
        check(!closed) { "WeftBitmapTexture is closed" }
        if (epoch == lastUploadedEpoch) return false
        lastUploadedEpoch = epoch
        uploadDirectBuffer(buf, byteOffset)
        return true
    }

    private fun uploadDirectBuffer(buf: ByteBuffer, byteOffset: Int) {
        val end = byteOffset + expectedByteCount
        require(byteOffset >= 0 && end <= buf.capacity()) {
            "Slot buffer capacity (${buf.capacity()} B) < required range [$byteOffset, $end)"
        }

        val backIndex = frontIndex xor 1
        val targetBitmap = bitmaps[backIndex]

        // Zero-alloc window positioning (NEVER call buf.slice()!)
        val prevLimit = buf.limit()
        val prevPos = buf.position()
        try {
            buf.limit(end)
            buf.position(byteOffset)
            targetBitmap.copyPixelsFromBuffer(buf)
        } finally {
            buf.limit(prevLimit)
            buf.position(prevPos)
        }

        // Force BitmapShader to discard cached SkShader* and pick up the bumped SkPixelRef generationID.
        shaders[backIndex].setLocalMatrix(IDENTITY_MATRIX)
        frontIndex = backIndex
        frameStamp++
    }

    public fun releaseActiveSlot() {
        val slot = activeSlot
        val reader = lastReader
        if (slot >= 0 && reader != null) {
            activeSlot = -1
            reader.releaseSlot(slot)
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        releaseActiveSlot()
        lastReader = null
        bitmaps[0].recycle()
        bitmaps[1].recycle()
    }

    private companion object {
        val IDENTITY_MATRIX: Matrix = Matrix()

        fun createBackingBitmap(
            width: Int,
            height: Int,
            config: Bitmap.Config,
            colorMode: WeftTextureColorMode,
        ): Bitmap {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                config == Bitmap.Config.ARGB_8888 &&
                colorMode == WeftTextureColorMode.DATA_RAW
            ) {
                return Bitmap.createBitmap(
                    /* display = */ null,
                    width,
                    height,
                    config,
                    /* hasAlpha = */ true,
                    ColorSpace.get(ColorSpace.Named.LINEAR_SRGB),
                )
            }
            return Bitmap.createBitmap(width, height, config)
        }
    }
}
```

---

## 4. Backdrop / FBO Pacer Coordination (`WeftClaimEpoch` & `WeftClaimGate`)

### 4.1 Design Goals
Expensive offscreen FBO captures (`layerBackdrop`, `dedicatedSurfaceLayer`, `GraphicsLayer.record { drawContent() }`) must never re-record blindly at 120 Hz on Adreno 613. They need:
1. **Claim-Epoch Gating:** Skip `record {}` whenever upstream Weft channels did not claim a new slot since the last capture.
2. **Cadence / Interval Pacing:** Run backdrop FBO capture at a lower cadence (e.g., 60 Hz / `16.67 ms` or `cadenceDivisor = 2`) while foreground Liquid Glass / gesture transforms stay locked at 120 Hz.
3. **Explicit Invalidation:** Immediately force a re-record on non-Weft state transitions (e.g., album art change, theme change, layout resize).
4. **Adaptive Thermal / Frame-Budget Backoff:** Optional hook that steps down backdrop FBO cadence ($1\times \rightarrow 2\times \rightarrow 4\times$) if recent frame durations cross the 120 Hz budget headroom threshold ($6.5\text{ ms}$).

### 4.2 Reference Implementation (`WeftClaimSource` & `WeftClaimGate`)

```kotlin
package dev.weft.compose.pacer

import androidx.compose.runtime.Stable

/**
 * Lightweight, zero-allocation monotonic claim epoch exposed by [WeftFrameHub],
 * [WeftShaderDrawNode], and [WeftShaderEffectNode].
 */
public interface WeftClaimSource {
    /** Monotonically increments by 1 every time claimNext() returns >= 0. Starts at 0. */
    public val claimEpoch: Long
    /** Frame timestamp (Choreographer frameTimeNanos) of the most recent claim. */
    public val lastClaimFrameNanos: Long
}

/**
 * Zero-allocation FBO / backdrop capture pacer.
 *
 * Gates expensive `GraphicsLayer.record { ... }` calls against:
 * 1. Upstream Weft claim epochs (skips recording when nothing new was published).
 * 2. Minimum wall-time interval (`minIntervalNanos`, e.g., 16_666_667L for 60 Hz cap).
 * 3. Claim cadence divisor (`cadenceDivisor`, e.g., 2 = every 2nd claimed VSYNC).
 * 4. Optional adaptive frame-budget backoff (`frameBudgetNanos`) under GPU load.
 */
@Stable
public class WeftClaimGate(
    public val minIntervalNanos: Long = 0L,
    public val cadenceDivisor: Int = 1,
    public val frameBudgetNanos: Long = 0L,
    public val maxAdaptiveDivisor: Int = 4,
) {
    init {
        require(minIntervalNanos >= 0L) { "minIntervalNanos must be >= 0" }
        require(cadenceDivisor >= 1) { "cadenceDivisor must be >= 1" }
        require(maxAdaptiveDivisor >= cadenceDivisor) { "maxAdaptiveDivisor must be >= cadenceDivisor" }
    }

    public var lastRecordedEpoch: Long = -1L
        private set
    public var lastRecordedFrameNanos: Long = Long.MIN_VALUE
        private set

    private var forceNext: Boolean = true
    private var adaptiveDivisor: Int = cadenceDivisor
    private var consecutiveHotFrames: Int = 0
    private var consecutiveCoolFrames: Int = 0

    /** Fast check: did upstream advance at least once since our last FBO capture? */
    public fun hasNewFrameSince(currentEpoch: Long): Boolean =
        forceNext || (currentEpoch > lastRecordedEpoch)

    /**
     * Full pacing gate for single-source FBO capture.
     * Returns `true` iff the backdrop should execute `record { ... }` on this VSYNC.
     */
    public fun shouldRecord(currentEpoch: Long, frameTimeNanos: Long): Boolean {
        if (forceNext) return true
        if (currentEpoch <= lastRecordedEpoch) return false

        val epochDelta = currentEpoch - lastRecordedEpoch
        if (epochDelta < adaptiveDivisor) return false

        if (minIntervalNanos > 0L && lastRecordedFrameNanos != Long.MIN_VALUE) {
            val elapsed = frameTimeNanos - lastRecordedFrameNanos
            // Apply 0.5 ms jitter slack so 60 Hz pacing doesn't alias into 40 Hz at 120 Hz VSYNC
            val effectiveInterval = (minIntervalNanos - JITTER_SLACK_NS).coerceAtLeast(0L)
            if (elapsed < effectiveInterval) return false
        }
        return true
    }

    /** Convenience overload reading directly from a [WeftClaimSource] (e.g., WeftFrameHub). */
    public fun shouldRecord(source: WeftClaimSource, frameTimeNanos: Long): Boolean =
        shouldRecord(source.claimEpoch, frameTimeNanos)

    /** Multi-source composite gate (zero allocation: combines two independent epochs). */
    public fun shouldRecord(epochA: Long, epochB: Long, frameTimeNanos: Long): Boolean =
        shouldRecord(epochA + epochB, frameTimeNanos)

    /** Must be called immediately after executing `backdropLayer.record { ... }`. */
    public fun markRecorded(currentEpoch: Long, frameTimeNanos: Long) {
        lastRecordedEpoch = currentEpoch
        lastRecordedFrameNanos = frameTimeNanos
        forceNext = false
    }

    /** Forces next [shouldRecord] to return `true` (e.g., on theme, artwork, or bounds change). */
    public fun invalidate() {
        forceNext = true
    }

    /**
     * Optional adaptive GPU-pressure feedback (feed from FrameMetrics.TOTAL_DURATION).
     * Steps backdrop FBO down to 60/30 Hz if frames breach 80% of [frameBudgetNanos].
     */
    public fun reportFrameDurationNanos(durationNanos: Long) {
        if (frameBudgetNanos <= 0L) return
        val hotThreshold = (frameBudgetNanos * 4L) / 5L   // 80% (~6.66 ms @ 120 Hz)
        val coolThreshold = (frameBudgetNanos * 3L) / 5L  // 60% (~5.00 ms @ 120 Hz)

        if (durationNanos > hotThreshold) {
            consecutiveCoolFrames = 0
            if (++consecutiveHotFrames >= 3 && adaptiveDivisor < maxAdaptiveDivisor) {
                adaptiveDivisor = (adaptiveDivisor * 2).coerceAtMost(maxAdaptiveDivisor)
                consecutiveHotFrames = 0
            }
        } else if (durationNanos < coolThreshold && adaptiveDivisor > cadenceDivisor) {
            consecutiveHotFrames = 0
            if (++consecutiveCoolFrames >= 30) {
                adaptiveDivisor = (adaptiveDivisor / 2).coerceAtLeast(cadenceDivisor)
                consecutiveCoolFrames = 0
            }
        }
    }

    private companion object {
        const val JITTER_SLACK_NS: Long = 500_000L // 0.5 ms VSYNC phase tolerance
    }
}
```

---

## 5. Streamify Production Integration Blueprints

### 5.1 `LiquidGlass` (`Modifier.streamifyGlass` — API 33+ AGSL + API 31–32 Blur + <31 No-Op)
* **Channel Schema (48 B / 12 floats):**
  `[0..3] = uCornerRadii`, `[4] = uPadPx`, `[5] = uRimWidthPx`, `[6] = uRefractPx`, `[7] = uDispersion`, `[8] = uInlineBlurPx`, `[9] = uPressProgress`, `[10] = uVibrancy`, `[11] = uAdaptiveDarkStrength` (luminance EMA).
* **Result:** Eliminates `Agsl33Isolated` / `Blur31Isolated` boilerplate, removes per-frame `FloatArray` staging, and achieves **$0\text{ B/frame}$ + $0$ `RenderEffect` re-wraps** whenever press/luminance/size are stationary.

```kotlin
val glassBlurCache = remember { WeftBlurCache(maxRadiusPx = 28f, stepPx = 0.5f) }

Box(
    modifier = Modifier.weftShaderEffect(
        hub = glassHub,
        agslSource = LIQUID_GLASS_AGSL,
        inputShaderName = "content",
        uniformEpsilon = 5e-4f,
        blurCache = glassBlurCache,
        onBlurFallback = {
            // API 31-32 hardware blur fallback (0 B after warmup)
            blurRadiusPx = floatAt(8)
            clip = true
            shape = glassShape
        },
        onUniforms = {
            // API 33+ AGSL uniforms (cursor dirty-checked -> 0 B & 0 re-wraps when static)
            setFloat("uSize", widthPx, heightPx)
            setFloat("uCornerRadii", floatAt(0), floatAt(1), floatAt(2), floatAt(3))
            setFloat("uPadPx", floatAt(4))
            setFloat("uRimWidthPx", floatAt(5))
            setFloat("uRefractPx", floatAt(6))
            setFloat("uDispersion", floatAt(7))
            setFloat("uInlineBlurPx", floatAt(8))
            setFloat("uPressProgress", floatAt(9))
            setFloat("uVibrancy", floatAt(10))
            setFloat("uAdaptiveDarkStrength", floatAt(11))
            clip = true
            shape = glassShape
        },
    )
) { content() }
```

### 5.2 `SovereignGpuVisualizer` + `FftDataTexture` (Zero-Copy 1024×1 `ARGB_8888` Data Texture)
* **Single-Slot Packed Schema (4,128 B / slot):**
  - Bytes `0..31` (floats `0..7`): scalar audio metrics (`uTime`, `uBassEnergy`, `uMidEnergy`, `uTrebleEnergy`, `uBeatPhase`, `uRmsDb`).
  - Bytes `32..4127` ($4,096\text{ B}$): raw $1024 \times 1$ `ARGB_8888` (`0xAABBGGRR`) FFT bin row written directly by the DSP producer into the Weft C11 slot arena—**eliminating `FloatArray(1024)` and `ByteArray(4096)` completely**.
* **Call Site (Strictly $0\text{ B/frame}$ even at 120 Hz):**

```kotlin
val fftTexture = remember {
    WeftBitmapTexture(
        width = 1024,
        height = 1,
        config = Bitmap.Config.ARGB_8888,
        colorMode = WeftTextureColorMode.DATA_RAW, // LINEAR_SRGB + setInputBuffer()
    )
}
DisposableEffect(fftTexture) { onDispose { fftTexture.close() } }

Box(
    modifier = Modifier
        .fillMaxSize()
        .weftShaderDraw(
            reader = visualizerReader,
            agslSource = SOVEREIGN_VISUALIZER_AGSL,
            enabled = isPlaying,
            onFallbackDraw = { canvas, floats, _, w, h ->
                drawLegacy2dSpectrum(canvas, floats, w, h) // API < 33 safe fallback
            },
            onUniforms = {
                // Coordinated push from same claimed slot at byteOffset = 32 (0 extra hazard pin)
                fftTexture.uploadSlot(
                    epoch = prodTimestampNs,
                    buf = visualizerReader.byteView(slotIndex),
                    byteOffset = 32,
                )
                setFloat("uResolution", widthPx, heightPx)
                setFloat("uTime", floatAt(0) + ageSeconds)
                setFloat("uEnergy", floatAt(1), floatAt(2), floatAt(3), floatAt(4))
                setInputBuffer("uFftTex", fftTexture) // Raw linear bytes, 0 gamma distortion
            },
        )
)
```

### 5.3 `AppleMusicMeshBackdrop` + `layerBackdrop` FBO Pacer (60 Hz Capture, 120 Hz Foreground)

```kotlin
val backdropGate = remember {
    WeftClaimGate(
        minIntervalNanos = 16_666_667L, // Cap backdrop FBO capture at 60 Hz
        cadenceDivisor = 2,             // Every 2nd 120 Hz VSYNC
        frameBudgetNanos = 8_333_333L,  // Auto-step to 30 Hz if Adreno 613 exceeds 6.66 ms
    )
}

// Invalidate immediately when track palette changes even if mesh channel is paused:
LaunchedEffect(currentArtworkId) { backdropGate.invalidate() }

// Inside backdrop capture modifier's drawWithContent:
if (backdropGate.shouldRecord(meshHub, currentFrameNanos)) {
    backdropLayer.record { this@drawWithContent.drawContent() }
    backdropGate.markRecorded(meshHub.claimEpoch, currentFrameNanos)
}
drawLayer(backdropLayer)
```

---

## 6. Complexity Budget ("What We Are NOT Building")

* **No raw `AHardwareBuffer` / EGL `GL_TEXTURE_EXTERNAL_OES` zero-copy upload path in v1:** `Bitmap.copyPixelsFromBuffer` on a $4\text{ KB}$ ($1024 \times 1$) FFT row takes **$< 1.2\ \mu\text{s}$** on Snapdragon 4 Gen 2 L1/L2 cache and integrates natively with HWUI `RuntimeShader.setInputBuffer` without breaking Compose `Canvas` / `dumpsys gfxinfo`. Only consider `AHardwareBuffer` + `Bitmap.wrapHardwareBuffer` if a future use case uploads $> 512\text{ KB}$ textures (e.g., 720p video frames) at 120 Hz.
* **No AGSL bytecode / uniform reflection parser:** Relying on caller-invoked typed setters (`setFloat`, `setInputBuffer`) avoids reflection, string-to-type lookup tables, and startup parsing latency.
* **No Streamify shader source strings or Glass preset constants inside `dev.weft:weft-compose`:** All primitives remain 100% domain-agnostic.

---

## 7. Phased Rollout & Rollback Plan

1. **Phase 1 — `weft-core` `byteView(slot)` + `WeftBitmapTexture` + `WeftClaimGate`:**
   - Purely additive changes in `WeftSlotChannel.kt` and `dev.weft.compose.{texture,pacer}`.
   - *Rollback:* Zero impact on existing `WeftSlotReader` or `WeftCanvasNode` callers.
2. **Phase 2 — `Modifier.weftShaderEffect` & `Modifier.weftShaderDraw`:**
   - Land `Agsl33Backend`, `Blur31Backend`, `NoOpCompatBackend`, and `UniformDirtyTracker` reusing `WeftSlotSource`, `WeftFrameHub`, and `WeftBlurCache` from Workstream 1.
   - *Rollback:* Feature-flagged per consumer surface.
3. **Phase 3 — Streamify Surface Cutover:**
   - Migrate in risk-ascending order: `FftDataTexture` / `SovereignGpuVisualizer` $\rightarrow$ `AppleMusicMeshBackdrop` (`WeftClaimGate`) $\rightarrow$ `Modifier.streamifyGlass` (`weftShaderEffect`).

---

## 8. Verification, Tests & Documentation Matrix (per `AGENTS.md`)

### 8.1 Unit, Robolectric & Instrumentation Test Suite (`weft-compose/src/test/` & `weft-core/src/test/`)

| Test Suite & Case | Environment | Falsifiable Assertion |
| :--- | :--- | :--- |
| `WeftSlotReaderByteViewTest.byteView_zeroAlloc_andIndependentCursors` | JVM / Android | Two readers on same channel mutate `byteView(0).position()` independently; `byteView(0) === byteView(0)` across 1,000 calls. |
| `WeftBitmapTextureTest.skipsCopyWhenNoNewSlot` | Robolectric (API 33/35) | `claimNext() == -1` $\rightarrow$ `uploadIfNew()` returns `false`, `frameStamp` stays $0$, `copyPixelsFromBuffer` call count $= 0$. |
| `WeftBitmapTextureTest.pingPongSwapsAndReleasesSlot` | Robolectric (API 33/35) | Upload slot $0$ then slot $1$ $\rightarrow$ `bitmap` alternates `bitmaps[1]` $\rightarrow$ `bitmaps[0]`, `frameStamp == 2`, `releaseSlot` called cleanly on `close()`. |
| `WeftBitmapTextureTest.coordinatedPushDeduplicatesEpoch` | Robolectric (API 33/35) | Calling `uploadSlot(epoch = 7, ...)` twice copies pixels **once** (`frameStamp == 1`). |
| `WeftShaderApiIsolationTest.noClassLinkageBelowTargetApi` | Robolectric `@Config(sdk = [26, 30, 31, 32, 33, 35])` | Instantiate `Modifier.weftShaderEffect` & `Modifier.weftShaderDraw` across all 6 SDKs: API 26–30 resolves `NoOpCompatBackend`, API 31–32 resolves `Blur31Backend`, API 33+ resolves `Agsl33Backend` with **zero `NoClassDefFoundError` / `VerifyError`**. |
| `UniformDirtyTrackerTest.steadyStateZeroRenderEffectRebuild` | JVM | Push identical floats (and within $\epsilon = 10^{-4}$) for 120 frames $\rightarrow$ `buildRuntimeRenderEffect()` called **exactly once** (frame 0). Perturb 1 float by $10^{-3}$ $\rightarrow$ called a 2nd time. |
| `WeftClaimGateTest.cadenceAndAdaptiveBackoff` | JVM | At 120 Hz with `cadenceDivisor = 2` + `minIntervalNanos = 16.67 ms`, 120 claims trigger exactly $60$ `shouldRecord == true`. Inject 3 consecutive $7.5\text{ ms}$ durations $\rightarrow$ steps down to $30$ Hz ($4\times$); recovers after 30 cool frames. |

### 8.2 Documentation & Script Gate (Same PR)
* Update **`docs/systems/S02-weft-core.md`** and **`docs/systems/S03-jni-bridge.md`**: document `WeftSlotReader.byteView(slot)` pre-mapped view lifecycle and little-endian `ARGB_8888` (`0xAABBGGRR`) memory layout.
* Update **`docs/systems/S04-compose-heddle.md`**: document `Modifier.weftShaderEffect`, `Modifier.weftShaderDraw`, AOSP `RenderEffect` snapshot semantics + `UniformDirtyTracker`, `Agsl33Backend`/`Blur31Backend` API isolation, ping-pong `WeftBitmapTexture`, and `WeftClaimGate`.
* Run documentation verification gate:
  ```bash
  python3 scripts/verify_docs.py
  ```

### 8.3 On-Device Profiling Gate (Vivo V2336 — Adreno 613, Android 16, 120 Hz)

| Benchmark Cell | Measurement Source | Pass Threshold |
| :--- | :--- | :--- |
| **`weftShaderDraw` + `WeftBitmapTexture` ($1024 \times 1$ FFT @ 120 Hz)** | JVMTI `libweft_alloc_audit.so` + `dumpsys gfxinfo framestats` | **$0\text{ B/frame}$** on `main`; UI `anim+draw` p99 $\le 2.5\text{ ms}$; total frame p99 $\le 8.33\text{ ms}$ |
| **`weftShaderEffect` (Liquid Glass steady state, 8 s @ 120 Hz)** | JVMTI `alloc-audit` + Perfetto `RenderEffect` count | **$0\text{ B/frame}$**, $0$ `createRuntimeShaderEffect` calls after frame 0, $0$ `invalidateLayer()` calls |
| **`weftShaderEffect` (Liquid Glass active press/refraction)** | `dumpsys gfxinfo` + `FrameMetrics.GPU_DURATION` | Frame p99 $\le 8.33\text{ ms}$, $0$ recompositions, $0$ re-layouts |
| **Backdrop FBO with `WeftClaimGate` (60 Hz cap + 120 Hz glass)** | Perfetto `RenderNode::record` slice count | $\le 60$ backdrop FBO captures/sec (50% GPU tile bandwidth saved vs. 120 Hz), $0$ captures when idle |