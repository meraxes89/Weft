# Architecture Specification: KMP `commonMain` Migration & Maven Publishing (`dev.weft:weft-*`)

| Field | Value |
| :--- | :--- |
| **Status** | Proposed Architecture & Migration Plan (Workstream 5) |
| **Artifacts** | `dev.weft:weft-bom`, `dev.weft:weft-core`, `dev.weft:weft-compose` |
| **KMP Targets** | `androidTarget()`, `jvm()`, `iosArm64()`, `iosSimulatorArm64()`, `wasmJs(browser)` |
| **Toolchain Baseline** | Kotlin `2.1.0`, AGP `8.7.3`, JetBrains Compose Multiplatform `1.7.3` (delegates to AndroidX Compose `1.7.6` on Android) |
| **First Production Consumer** | Streamify (`composeApp/src/commonMain` — Android, Desktop JVM, iOS, WasmJS) |
| **Non-Negotiable Invariant** | **Zero regression on Android:** C11 `weft.c`/`fanout.c`, ARMv8.2 LSE, `@CriticalNative`, `DirectByteBuffer`, `Choreographer`, 22–87 ns kernel p99, $0\text{ B/frame}$ |

---

## 1. Executive Verdict & Five Critical KMP / Gradle Traps

Migrating an Android-first NDK + Compose library into a 5-target KMP library consumable directly from `composeApp/src/commonMain` has **five non-obvious compiler and publishing landmines**. This architecture eliminates every one of them upfront:

1. **Trap #1 — `expect class WeftFloatView` $\neq$ `actual typealias = java.nio.FloatBuffer` Method Mismatch:**
   Defining `operator fun set(index: Int, value: Float): Unit` or `val capacity: Int` inside `expect class WeftFloatView` **fails to compile** with `actual typealias WeftFloatView = java.nio.FloatBuffer` because `FloatBuffer` exposes `put(int, float): FloatBuffer` (returns `FloatBuffer`, not `Unit`) and `capacity(): Int` (a method, not a property). Wrapping `FloatBuffer` in a normal `actual class` would allocate a wrapper object and defeat zero-alloc parity.
   - **Solution — Exact-Signature `actual typealias` + `commonMain` Inline Operator Extensions:** Mirror `java.nio.*Buffer`'s exact JVM method signatures on `expect class WeftFloatView`, `WeftIntView`, and `WeftByteView` (`get(index: Int)`, `put(index: Int, value): WeftFloatView`, `capacity(): Int`), and provide `inline operator fun WeftFloatView.set(...)` in `commonMain`. On Android and Desktop JVM, `WeftFloatView` **erases directly to `java.nio.FloatBuffer`** with **zero wrapper allocation, zero static trampolines, and 100% binary compatibility**.

2. **Trap #2 — Multi-OS GitHub Actions Publishing Corrupts `.module` Metadata:**
   Because Streamify declares `android`, `jvm`, `iosArm64`, `iosSimulatorArm64`, and `wasmJs` in `composeApp`, Gradle requires **all 5 target variants** to be listed inside `dev.weft:weft-core-<ver>.module` and `dev.weft:weft-compose-<ver>.module`. Publishing from Linux (`ubuntu-latest`) omits Apple targets; publishing sequentially from Linux + macOS causes the second runner to **overwrite the root `.module` file** with only its own targets.
   - **Solution:** Execute `release.yml` publication on a single **`macos-14` (Apple Silicon)** runner with Android NDK + JDK 17 pre-configured, compiling and publishing all 5 targets atomically in **one Gradle invocation** so the generated `.module` metadata is complete and verified.

3. **Trap #3 — AGP `com.android.kotlin.multiplatform.library` Lacks Mature CMake Parity in AGP 8.7.3:**
   Switching away from `com.android.library` on AGP 8.7.3 risks breaking `externalNativeBuild { cmake { ... } }` and NDK ABI filters (`arm64-v8a`, `armeabi-v7a`, `x86_64`).
   - **Solution:** Keep **`com.android.library`** alongside **`org.jetbrains.kotlin.multiplatform`** with `androidTarget { publishLibraryVariants("release") }`, and **remove** the legacy manual `publications { register<MavenPublication>("release") }` block (KMP creates `kotlinMultiplatform` + `androidRelease` + `jvm` + `ios*` + `wasmJs` publications automatically).

4. **Trap #4 — `WeftTextSweep` Doesn't Need `android.graphics.Canvas`:**
   In Workstream 3, ghost-free per-word lift used `android.graphics.Canvas.clipOutRect(...)`. In Compose Multiplatform 1.7.x `commonMain`, `androidx.compose.ui.graphics.Canvas.clipRect(l, t, r, b, ClipOp.Difference)` compiles directly to `clipOutRect` on Android API 26+ and `SkCanvas::clipRect(kDifference)` on Skiko (JVM/iOS/WasmJS) with $0\text{ B}$ allocation.
   - **Result:** `Modifier.weftCanvasScope`, `Modifier.weftPlayheadCanvas`, `Modifier.weftLayer`, `Modifier.weftTextSweep`, `WeftIndexObserver`, `WeftPlayheadChannel`, `WeftFrameHub`, and `WeftClaimGate` all live **100% in `commonMain`**.

5. **Trap #5 — `androidx.lifecycle.ViewModel` Pollutes `weft-core`:**
   `weft-core` currently depends on `androidx.lifecycle:lifecycle-viewmodel-compose` for `WeftChannel`.
   - **Solution:** `WeftSlotChannel` and `WeftPlayheadChannel` implement pure Kotlin stdlib `AutoCloseable` in `weft-core/commonMain` (zero AndroidX or Compose dependencies). Compose lifecycle binding moves to `@Composable fun rememberWeftSlotChannel(...)` / `rememberWeftPlayheadChannel(...)` (`DisposableEffect`) in `weft-compose/commonMain`, with a `@Deprecated` `ViewModel` bridge kept solely in `weft-compose/androidMain` for legacy Android callers.

---

## 2. Module Topology & Source Set Hierarchy

Keep the Gradle build root in `android/` (preserving all relative `../../../core/c/` CMake paths and `WeftBenchApp` untouched) while upgrading `weft-core` and `weft-compose` into full 5-target KMP modules.

```text
Weft/
├── core/c/                          # Unchanged C11 Triad + 8-slot Hazard-Pin Fanout
└── android/                         # Existing Gradle root (settings.gradle.kts)
    ├── weft-bom/                    # java-platform -> dev.weft:weft-bom
    ├── weft-core/                   # KMP: android, jvm, iosArm64, iosSimulatorArm64, wasmJs
    │   └── src/
    │       ├── commonMain/kotlin/   # WeftFloatView/IntView/ByteView, WeftSlotChannel, WeftPlayheadChannel, FreshnessRing
    │       ├── commonTest/kotlin/   # Cross-platform Triad/Fanout/Playhead/Extrapolator tests
    │       ├── jvmAndAndroidMain/   # Shared actual typealias = java.nio.*Buffer + System.nanoTime()
    │       ├── androidMain/         # C11 JNI (@CriticalNative API 34+) + cpp/CMakeLists.txt
    │       ├── jvmMain/             # Pure-JVM 128B-padded VarHandle + DirectByteBuffer hazard-pin fanout
    │       ├── iosMain/             # Kotlin/Native AtomicInt/AtomicLong + clock_gettime_nsec_np
    │       └── wasmJsMain/          # Single-threaded cooperative 8-slot ring + performance.now()
    ├── weft-compose/                # KMP + JetBrains Compose Multiplatform 1.7.3
    │   └── src/
    │       ├── commonMain/kotlin/   # BaseWeftDrawNode, WeftFrameHub, weftLayer, weftCanvasScope,
    │       │                        # weftPlayheadCanvas, weftTextSweep, WeftIndexObserver,
    │       │                        # weftShaderEffect/Draw, WeftClaimGate, WeftBlurCache
    │       ├── commonTest/kotlin/   # FakeWeftSlotSource + FakeWeftFrameDriver tests (runs on JVM/Android/iOS/Wasm)
    │       ├── androidMain/kotlin/  # Choreographer driver, Agsl33Backend/Blur31Backend, ping-pong Bitmap,
    │       │                        # Modifier.weftCanvas (raw android.graphics.Canvas), legacy ViewModel bridge
    │       └── skikoMain/kotlin/    # Shared by jvmMain + iosMain + wasmJsMain:
    │                                # withFrameNanos driver, Skiko RuntimeEffect + ImageFilter, Skia Image texture
    └── WeftBenchApp/                # Android-only benchmark app (consumes weft-core + weft-compose android variant)
```

### Custom Source Set Tree (`applyDefaultHierarchyTemplate()` + 2 Shared Intermediate Sets)

```text
                    commonMain
                   /          \
        jvmAndAndroidMain    nonJvmMain (weft-core)
           /         \          /       \
     androidMain   jvmMain   iosMain  wasmJsMain
                              /    \
                      iosArm64  iosSimulatorArm64

In weft-compose:
                    commonMain
                   /          \
            androidMain      skikoMain
                            /    |    \
                       jvmMain iosMain wasmJsMain
```

---

## 3. `weft-core` `commonMain` `expect`/`actual` Architecture

### 3.1 Zero-Alloc Buffer Views (`WeftFloatView`, `WeftIntView`, `WeftByteView`)

By matching `java.nio.*Buffer`'s exact JVM method signatures inside `expect class`, `jvmAndAndroidMain` compiles via `actual typealias` with **zero wrapper objects and zero bytecode indirection**:

```kotlin
// weft-core/src/commonMain/kotlin/dev/weft/WeftViews.kt
package dev.weft

public expect class WeftFloatView {
    public fun get(index: Int): Float
    public fun put(index: Int, value: Float): WeftFloatView
    public fun capacity(): Int
}

public expect class WeftIntView {
    public fun get(index: Int): Int
    public fun put(index: Int, value: Int): WeftIntView
    public fun capacity(): Int
}

public expect class WeftByteView {
    public fun get(index: Int): Byte
    public fun put(index: Int, value: Byte): WeftByteView
    public fun getInt(index: Int): Int
    public fun putInt(index: Int, value: Int): WeftByteView
    public fun getLong(index: Int): Long
    public fun putLong(index: Int, value: Long): WeftByteView
    public fun getFloat(index: Int): Float
    public fun putFloat(index: Int, value: Float): WeftByteView
    public fun capacity(): Int
}

// Idiomatic Kotlin bracket syntax — inlined away completely at compile time (0 B, 0 call overhead)
public inline operator fun WeftFloatView.set(index: Int, value: Float) { put(index, value) }
public inline operator fun WeftIntView.set(index: Int, value: Int) { put(index, value) }
public inline operator fun WeftByteView.set(index: Int, value: Byte) { put(index, value) }

/** Monotonic nanosecond clock (CLOCK_MONOTONIC / System.nanoTime / CLOCK_UPTIME_RAW / performance.now). */
public expect fun weftNanoTime(): Long
```

#### `jvmAndAndroidMain` Actuals (Zero Overhead)
```kotlin
// weft-core/src/jvmAndAndroidMain/kotlin/dev/weft/WeftViews.jvmAndAndroid.kt
package dev.weft

public actual typealias WeftFloatView = java.nio.FloatBuffer
public actual typealias WeftIntView = java.nio.IntBuffer
public actual typealias WeftByteView = java.nio.ByteBuffer

public actual fun weftNanoTime(): Long = System.nanoTime()
```

#### `nonJvmMain` (`iosMain` + `wasmJsMain`) Actuals (Pre-Allocated Little-Endian Views)
```kotlin
// weft-core/src/nonJvmMain/kotlin/dev/weft/WeftViews.nonJvm.kt
package dev.weft

/**
 * Zero-allocation little-endian view over a pre-allocated slot ByteArray.
 * One instance per slot is created at channel init — 0 B allocated per frame.
 */
public actual class WeftByteView internal constructor(
    internal val bytes: ByteArray,
) {
    public actual fun get(index: Int): Byte = bytes[index]
    public actual fun put(index: Int, value: Byte): WeftByteView {
        bytes[index] = value
        return this
    }

    public actual fun getInt(index: Int): Int =
        (bytes[index].toInt() and 0xFF) or
            ((bytes[index + 1].toInt() and 0xFF) shl 8) or
            ((bytes[index + 2].toInt() and 0xFF) shl 16) or
            ((bytes[index + 3].toInt() and 0xFF) shl 24)

    public actual fun putInt(index: Int, value: Int): WeftByteView {
        bytes[index] = (value and 0xFF).toByte()
        bytes[index + 1] = ((value ushr 8) and 0xFF).toByte()
        bytes[index + 2] = ((value ushr 16) and 0xFF).toByte()
        bytes[index + 3] = ((value ushr 24) and 0xFF).toByte()
        return this
    }

    public actual fun getLong(index: Int): Long {
        val lo = getInt(index).toLong() and 0xFFFF_FFFFL
        val hi = getInt(index + 4).toLong()
        return lo or (hi shl 32)
    }

    public actual fun putLong(index: Int, value: Long): WeftByteView {
        putInt(index, (value and 0xFFFF_FFFFL).toInt())
        putInt(index + 4, (value ushr 32).toInt())
        return this
    }

    public actual fun getFloat(index: Int): Float = Float.fromBits(getInt(index))

    public actual fun putFloat(index: Int, value: Float): WeftByteView =
        putInt(index, value.toRawBits())

    public actual fun capacity(): Int = bytes.size
}

public actual class WeftFloatView internal constructor(
    private val backing: WeftByteView,
) {
    public actual fun get(index: Int): Float = backing.getFloat(index shl 2)
    public actual fun put(index: Int, value: Float): WeftFloatView {
        backing.putFloat(index shl 2, value)
        return this
    }
    public actual fun capacity(): Int = backing.capacity() ushr 2
}

public actual class WeftIntView internal constructor(
    private val backing: WeftByteView,
) {
    public actual fun get(index: Int): Int = backing.getInt(index shl 2)
    public actual fun put(index: Int, value: Int): WeftIntView {
        backing.putInt(index shl 2, value)
        return this
    }
    public actual fun capacity(): Int = backing.capacity() ushr 2
}
```
> **Coherence guarantee:** Because `WeftFloatView` and `WeftIntView` read/write the **exact same `bytes: ByteArray`** as `WeftByteView` on iOS/WasmJS (just as `asFloatBuffer()`/`asIntBuffer()` alias the same `DirectByteBuffer` on Android/JVM), mixed-type slots like `SovereignGpuVisualizer` (floats `0..7` + RGBA bytes `32..4127`) and `WeftPlayheadChannel` (`Long` + `Float` + `Int`) work identically on all 5 platforms with **zero copying**.

### 3.2 Target Backend Strategy for `WeftSlotChannel` & `WeftSlotReader`

| Target | Backend Implementation | Atomics / Memory Ordering | Buffer Backing | Native Packaging | Shipping Phase |
| :--- | :--- | :--- | :--- | :--- | :---: |
| **`androidMain`** | Existing C11 `weft.c` + `fanout.c` + JNI (`@CriticalNative` API 34+) | ARMv8.2 LSE (`-moutline-atomics`), `alignas(128)`, Dekker `seq_cst` | Native `mmap` $\rightarrow$ pre-mapped `DirectByteBuffer` | Bundled `.so` in AAR (`arm64-v8a`, `armeabi-v7a`, `x86_64`) | **Existing (Unchanged)** |
| **`jvmMain`** | **Option B (Ships First):** Pure-JVM 8-slot hazard-pin fanout | `VarHandle` (`setRelease`, `getAcquire`, `fullFence`) + **128 B stride-32 `IntArray`** | `ByteBuffer.allocateDirect` (native byte order) | **Zero native `.dll`/`.dylib`/`.so` packaging** | **Phase 1 (Immediate)** |
| **`jvmMain` (Opt-in)** | Option A (Future Accelerator): Host C11 JNI (`libweft_jni`) | Same C11 `fanout.c` | Native `mmap` / `shm_open` | Classifier JARs (`linux-x64`, `macos-arm64`, `win-x64`) | Phase 2 (Only if IPC `shm_open` needed) |
| **`iosMain`** | Pure Kotlin/Native 8-slot hazard-pin fanout | `kotlin.concurrent.AtomicInt` / `AtomicLong` (LLVM `seq_cst`) | Pre-allocated `ByteArray` per slot | Pure `.klib` (0 cinterop) | **Phase 1 (Immediate)** |
| **`wasmJsMain`** | Single-threaded cooperative 8-slot ring | Plain fields (single JS event loop) | Pre-allocated `ByteArray` per slot | Pure `.klib` | **Phase 1 (Immediate)** |

#### Pure-JVM `VarHandle` 128-Byte-Padded Hazard-Pin Fanout (`jvmMain`)
Matches C11 `fanout.c`'s exact Dekker proof with zero false sharing and zero native-library extraction failure modes on Windows/macOS/Linux:

```kotlin
// weft-core/src/jvmMain/kotlin/dev/weft/WeftSlotChannel.jvm.kt
package dev.weft

import java.lang.invoke.MethodHandles
import java.lang.invoke.VarHandle
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

internal class JvmHazardFanout(
    val slotBytes: Int,
    val maxReaders: Int,
) {
    init {
        require(maxReaders in 1..MAX_READERS) { "maxReaders must be in 1..$MAX_READERS" }
    }

    // 8 pre-allocated off-heap DirectByteBuffers (native endianness, 0 GC pressure)
    private val slotBuffers: Array<ByteBuffer> = Array(SLOT_COUNT) {
        ByteBuffer.allocateDirect(slotBytes).order(ByteOrder.nativeOrder())
    }
    private val slotProdTs = LongArray(SLOT_COUNT)

    // 128-byte padded slots: 32 ints = 128 bytes per independent atomic (prevents L2 false sharing)
    private val meta = IntArray((2 + MAX_READERS) * PADDED_STRIDE) { NO_SLOT }
    private var curWriteSlot: Int = 0
    private val allocatedReaders = AtomicInteger(0)
    private val closed = AtomicBoolean(false)

    init {
        INT_ARRAY_VH.setVolatile(meta, PUB_SLOT_IDX, NO_SLOT)
    }

    fun rawSlotBuffer(slot: Int): ByteBuffer = slotBuffers[slot]
    fun slotProdTimestampNs(slot: Int): Long = slotProdTs[slot]

    fun beginWriteSlot(): Int = curWriteSlot

    /** Wait-free publisher: identical Dekker fence protocol to core/c/fanout.c. */
    fun commitAndNext(prodTsNs: Long): Int {
        if (closed.get()) return SLOT_CLOSED
        val published = curWriteSlot
        slotProdTs[published] = prodTsNs

        // 1. Release payload + prodTsNs into pub_slot
        INT_ARRAY_VH.setRelease(meta, PUB_SLOT_IDX, published)
        // 2. Dekker fullFence: orders pub_slot store strictly before scanning reader pins
        VarHandle.fullFence()

        var usedMask = 1 shl published
        val readerCount = allocatedReaders.get()
        for (r in 0 until readerCount) {
            val pin = INT_ARRAY_VH.getAcquire(meta, readerPinIdx(r)) as Int
            if (pin in 0 until SLOT_COUNT) {
                usedMask = usedMask or (1 shl pin)
            }
        }
        val freeMask = usedMask.inv() and ((1 shl SLOT_COUNT) - 1)
        val nextW = Integer.numberOfTrailingZeros(freeMask)
        curWriteSlot = nextW
        return nextW
    }

    fun allocateReaderId(): Int {
        val id = allocatedReaders.getAndIncrement()
        check(id < maxReaders) { "Exceeded maxReaders ($maxReaders) on WeftSlotChannel" }
        return id
    }

    /** Contention-free reader claim: 0 reader-reader cache-line bouncing, 0 torn reads. */
    fun claimNext(readerId: Int, prevSlot: Int): Int {
        if (closed.get()) return SLOT_CLOSED
        var s = INT_ARRAY_VH.getAcquire(meta, PUB_SLOT_IDX) as Int
        if (s == NO_SLOT || s == prevSlot) return SLOT_NONE

        val pinIdx = readerPinIdx(readerId)
        while (true) {
            INT_ARRAY_VH.setOpaque(meta, pinIdx, s)
            VarHandle.fullFence() // Dekker pair with producer
            val s2 = INT_ARRAY_VH.getAcquire(meta, PUB_SLOT_IDX) as Int
            if (s2 == s) return s
            if (s2 == NO_SLOT || s2 == prevSlot) {
                INT_ARRAY_VH.setRelease(meta, pinIdx, if (prevSlot >= 0) prevSlot else NO_SLOT)
                return SLOT_NONE
            }
            s = s2
        }
    }

    fun releaseSlot(readerId: Int) {
        INT_ARRAY_VH.setRelease(meta, readerPinIdx(readerId), NO_SLOT)
    }

    fun close() {
        closed.set(true)
    }

    private companion object {
        const val SLOT_COUNT = 8
        const val MAX_READERS = 6
        const val PADDED_STRIDE = 32 // 32 * 4 B = 128 B cache-line pair padding
        const val PUB_SLOT_IDX = 0
        const val NO_SLOT = 0xFF
        const val SLOT_NONE = -1
        const val SLOT_CLOSED = -2

        val INT_ARRAY_VH: VarHandle = MethodHandles.arrayElementVarHandle(IntArray::class.java)

        fun readerPinIdx(readerId: Int): Int = (2 + readerId) * PADDED_STRIDE
    }
}
```

### 3.3 Monotonic Clocks on Non-JVM Targets
* **`iosMain`:** `platform.posix.clock_gettime_nsec_np(platform.posix.CLOCK_UPTIME_RAW).toLong()` (matches `CADisplayLink` / Darwin monotonic nanoseconds, 0 allocations).
* **`wasmJsMain`:** `(kotlinx.browser.window.performance.now() * 1_000_000.0).toLong()` (sub-millisecond monotonic browser clock).

---

## 4. `weft-compose` `commonMain` `expect`/`actual` Architecture

### 4.1 Component Placement Matrix

| Primitive | Source Set | Notes |
| :--- | :--- | :--- |
| `Modifier.weftLayer` + `WeftLayerScope` | **`commonMain`** | Uses Compose 1.7+ `requireGraphicsContext().createGraphicsLayer()` + `placeWithLayer(0, 0, layer)` + `invalidateLayer()` across all 5 targets |
| `WeftFrameHub` + `rememberWeftFrameHub` | **`commonMain`** | Delegates frame pumping to `expect WeftFrameDriver` |
| `Modifier.weftCanvasScope` + `Modifier.weftPlayheadCanvas` | **`commonMain`** | Uses Compose `DrawScope` + unboxed SAM `fun interface` |
| `Modifier.weftTextSweep` + `WeftSweepSegments` + `WeftGlowPalette` | **`commonMain`** | Uses `TextLayoutResult`, `multiParagraph.paint`, `Canvas.clipRect(..., ClipOp.Difference)` (100% portable!) |
| `WeftTimestampIndex` + `WeftIndexObserver` + `WeftDiscreteIntEffect` | **`commonMain`** | Pure Kotlin + Compose `Channel.CONFLATED` / `MutableIntState` |
| `WeftClaimGate` + `WeftClaimSource` + `WeftBlurCache` | **`commonMain`** | Compose `BlurEffect` exists in `commonMain` (guarded by `expect fun supportsHardwareBlur(): Boolean`) |
| `Modifier.weftShaderEffect` + `Modifier.weftShaderDraw` | **`commonMain` API** + `expect WeftShaderBackend` | `androidMain`: `Agsl33Backend` / `Blur31Backend` / `NoOpCompatBackend`; `skikoMain`: Skia `RuntimeEffect` + `ImageFilter.makeRuntimeShader` |
| `WeftBitmapTexture` | **`commonMain` `expect class`** | `androidMain`: ping-pong `Bitmap` + `BitmapShader` + `setInputBuffer`; `skikoMain`: Skia `Bitmap`/`Image` + `makeShader` |
| `Modifier.weftCanvas` (raw `android.graphics.Canvas`) | **`androidMain` only** | Preserved untouched for Android callers & `WeftBenchApp` |
| `WeftChannel` (`ViewModel` subclass) | **`androidMain` only (`@Deprecated`)** | Replaced in `commonMain` by `rememberWeftSlotChannel` / `rememberWeftPlayheadChannel` |

### 4.2 Platform Frame Driver (`expect WeftFrameDriver`)

```kotlin
// weft-compose/src/commonMain/kotlin/dev/weft/compose/WeftFrameDriver.kt
package dev.weft.compose

import kotlinx.coroutines.CoroutineScope

internal fun interface WeftFrameTick {
    fun onFrame(frameTimeNanos: Long)
}

internal expect class WeftFrameDriver(
    coroutineScope: CoroutineScope?,
    onFrame: WeftFrameTick,
) {
    fun start()
    fun stop()
}
```

#### `androidMain`: Zero-Coroutine `Choreographer.FrameCallback` (Unchanged Hot Path)
```kotlin
// weft-compose/src/androidMain/kotlin/dev/weft/compose/WeftFrameDriver.android.kt
package dev.weft.compose

import android.view.Choreographer
import kotlinx.coroutines.CoroutineScope

internal actual class WeftFrameDriver actual constructor(
    coroutineScope: CoroutineScope?,
    private val onFrame: WeftFrameTick,
) : Choreographer.FrameCallback {

    private var scheduled = false

    actual fun start() {
        if (!scheduled) {
            scheduled = true
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    actual fun stop() {
        if (scheduled) {
            scheduled = false
            Choreographer.getInstance().removeFrameCallback(this)
        }
    }

    override fun doFrame(frameTimeNanos: Long) {
        scheduled = false
        onFrame.onFrame(frameTimeNanos)
    }
}
```

#### `skikoMain` (`jvmMain` + `iosMain` + `wasmJsMain`): Single-Coroutine `withFrameNanos` Loop
```kotlin
// weft-compose/src/skikoMain/kotlin/dev/weft/compose/WeftFrameDriver.skiko.kt
package dev.weft.compose

import androidx.compose.runtime.withFrameNanos
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

internal actual class WeftFrameDriver actual constructor(
    private val coroutineScope: CoroutineScope?,
    private val onFrame: WeftFrameTick,
) {
    private var running = false
    private var loopJob: Job? = null

    actual fun start() {
        if (running) return
        running = true
        val scope = coroutineScope ?: return
        // Single reusable coroutine loop — 0 coroutine allocations per VSYNC; cancels cleanly on stop()/AutoPark
        if (loopJob?.isActive == true) return
        loopJob = scope.launch {
            while (isActive && running) {
                val frameNanos = withFrameNanos { it }
                if (!running) break
                // Pause before callback; callback re-arms via start() if another frame is needed
                running = false
                onFrame.onFrame(frameNanos)
            }
        }
    }

    actual fun stop() {
        running = false
        loopJob?.cancel()
        loopJob = null
    }
}
```

### 4.3 `skikoMain` Shader & Texture Bridge (`SkikoShaderBackend` & `WeftBitmapTexture`)

```kotlin
// weft-compose/src/skikoMain/kotlin/dev/weft/compose/shader/SkikoShaderBackend.kt
package dev.weft.compose.shader

import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.RenderEffect
import androidx.compose.ui.graphics.asComposeRenderEffect
import dev.weft.compose.texture.WeftBitmapTexture
import org.jetbrains.skia.ImageFilter
import org.jetbrains.skia.RuntimeEffect
import org.jetbrains.skia.RuntimeShaderBuilder

internal class SkikoShaderBackend(skslSource: String) : WeftShaderBackend {
    override val supportsAgsl: Boolean = true
    override val supportsBlurFallback: Boolean = false

    private val effect: RuntimeEffect = RuntimeEffect.makeForShader(skslSource)
    private val builder: RuntimeShaderBuilder = RuntimeShaderBuilder(effect)

    override fun setFloat1(name: String, v0: Float) = builder.uniform(name, v0)
    override fun setFloat2(name: String, v0: Float, v1: Float) = builder.uniform(name, v0, v1)
    override fun setFloat3(name: String, v0: Float, v1: Float, v2: Float) = builder.uniform(name, v0, v1, v2)
    override fun setFloat4(name: String, v0: Float, v1: Float, v2: Float, v3: Float) =
        builder.uniform(name, v0, v1, v2, v3)
    override fun setInt1(name: String, v0: Int) = builder.uniform(name, v0)
    override fun setInt2(name: String, v0: Int, v1: Int) = builder.uniform(name, v0, v1)

    override fun setColorArgb(name: String, argb: Int) {
        val a = ((argb ushr 24) and 0xFF) / 255f
        val r = ((argb ushr 16) and 0xFF) / 255f
        val g = ((argb ushr 8) and 0xFF) / 255f
        val b = (argb and 0xFF) / 255f
        builder.uniform(name, r, g, b, a)
    }

    override fun setInputBuffer(name: String, texture: WeftBitmapTexture) {
        builder.child(name, texture.skiaShader)
    }

    override fun setInputShader(name: String, texture: WeftBitmapTexture) {
        builder.child(name, texture.skiaShader)
    }

    override fun buildRuntimeRenderEffect(inputShaderName: String): RenderEffect {
        // Invoked ONLY when UniformDirtyTracker confirms delta > epsilon
        return ImageFilter.makeRuntimeShader(
            runtimeShaderBuilder = builder,
            shaderName = inputShaderName,
            input = null,
        ).asComposeRenderEffect()
    }

    override fun applyToDrawPaint(paint: Paint): Boolean {
        paint.asFrameworkPaint().shader = builder.makeShader()
        return true
    }
}
```
> **AGSL vs. SkSL Note:** Add an optional parameter `skslSource: String = agslSource` on `Modifier.weftShaderEffect` / `weftShaderDraw` so callers whose shader is 100% shared pass one string, while shaders using Android-only `layout(color) uniform half4` can supply a 1-line SkSL header without any `expect`/`actual` in Streamify.

---

## 5. Gradle Build & Maven Publishing Specifications

### 5.1 `android/weft-core/build.gradle.kts`

```kotlin
import org.jetbrains.kotlin.gradle.ExperimentalWasmDsl
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("org.jetbrains.kotlin.multiplatform")
    id("com.android.library")
    id("maven-publish")
}

group = "dev.weft"
version = rootProject.version

kotlin {
    explicitApi()
    applyDefaultHierarchyTemplate()

    androidTarget {
        publishLibraryVariants("release")
        compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
    }

    jvm {
        compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
    }

    iosArm64()
    iosSimulatorArm64()

    @OptIn(ExperimentalWasmDsl::class)
    wasmJs {
        browser()
    }

    sourceSets {
        val commonMain by getting
        val commonTest by getting {
            dependencies { implementation(kotlin("test")) }
        }

        val jvmAndAndroidMain by creating { dependsOn(commonMain) }
        val nonJvmMain by creating { dependsOn(commonMain) }

        val androidMain by getting { dependsOn(jvmAndAndroidMain) }
        val jvmMain by getting { dependsOn(jvmAndAndroidMain) }
        val iosMain by getting { dependsOn(nonJvmMain) }
        val wasmJsMain by getting { dependsOn(nonJvmMain) }
    }
}

android {
    namespace = "dev.weft"
    compileSdk = 35
    defaultConfig {
        minSdk = 24
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64") }
        externalNativeBuild {
            cmake {
                arguments += listOf("-DANDROID_STL=none")
                cFlags += listOf("-O3", "-moutline-atomics")
            }
        }
    }
    externalNativeBuild {
        cmake { path = file("src/androidMain/cpp/CMakeLists.txt") }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

// KMP plugin registers kotlinMultiplatform + androidRelease + jvm + iosArm64 + iosSimulatorArm64 + wasmJs publications automatically!
// Do NOT add a manual components["release"] publication.
publishing {
    repositories {
        maven {
            name = "GitHubPackages"
            url = uri("https://maven.pkg.github.com/meraxes89/Weft")
            credentials {
                username = System.getenv("GITHUB_ACTOR") ?: findProperty("gpr.user")?.toString()
                password = System.getenv("GITHUB_TOKEN") ?: findProperty("gpr.key")?.toString()
            }
        }
    }
}
```

### 5.2 `android/weft-compose/build.gradle.kts`

```kotlin
import org.jetbrains.kotlin.gradle.ExperimentalWasmDsl
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("org.jetbrains.kotlin.multiplatform")
    id("com.android.library")
    id("org.jetbrains.compose")
    id("org.jetbrains.kotlin.plugin.compose")
    id("maven-publish")
}

group = "dev.weft"
version = rootProject.version

kotlin {
    explicitApi()
    applyDefaultHierarchyTemplate()

    androidTarget {
        publishLibraryVariants("release")
        compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
    }
    jvm {
        compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
    }
    iosArm64()
    iosSimulatorArm64()
    @OptIn(ExperimentalWasmDsl::class)
    wasmJs { browser() }

    sourceSets {
        val commonMain by getting {
            dependencies {
                api(project(":weft-core"))
                implementation(compose.runtime)
                implementation(compose.ui)
                implementation(compose.foundation)
            }
        }
        val commonTest by getting {
            dependencies { implementation(kotlin("test")) }
        }
        val androidMain by getting {
            dependencies {
                // Only needed for deprecated Android ViewModel bridge
                compileOnly("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
            }
        }
        val skikoMain by creating { dependsOn(commonMain) }
        val jvmMain by getting { dependsOn(skikoMain) }
        val iosMain by getting { dependsOn(skikoMain) }
        val wasmJsMain by getting { dependsOn(skikoMain) }
    }
}

android {
    namespace = "dev.weft.compose"
    compileSdk = 35
    defaultConfig { minSdk = 24 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
```

### 5.3 `android/weft-bom/build.gradle.kts`

```kotlin
plugins {
    id("java-platform")
    id("maven-publish")
}

group = "dev.weft"
version = rootProject.version

dependencies {
    constraints {
        // KMP root coordinates — Gradle Module Metadata resolves -android, -jvm, -iosarm64, -iossimulatorarm64, -wasm-js
        api("dev.weft:weft-core:${project.version}")
        api("dev.weft:weft-compose:${project.version}")
        // Explicit target coordinate alignment for non-GMM / enforcedPlatform consumers
        api("dev.weft:weft-core-android:${project.version}")
        api("dev.weft:weft-core-jvm:${project.version}")
        api("dev.weft:weft-compose-android:${project.version}")
        api("dev.weft:weft-compose-jvm:${project.version}")
    }
}

publishing {
    publications {
        create<MavenPublication>("bom") {
            from(components["javaPlatform"])
            artifactId = "weft-bom"
        }
    }
}
```

### 5.4 Streamify Consumer Usage (`composeApp/build.gradle.kts` — Zero Shims)

```kotlin
kotlin {
    sourceSets {
        commonMain.dependencies {
            implementation(project.dependencies.platform("dev.weft:weft-bom:0.3.0"))
            implementation("dev.weft:weft-core")
            implementation("dev.weft:weft-compose")
        }
    }
}
```

---

## 6. CI/CD Workflows & `.module` Smoke Verification

### 6.1 Fast PR CI (`.github/workflows/_ci-android.yml` on `ubuntu-latest`)
Run on every PR to keep turnaround fast while validating Android, Desktop JVM, WasmJS, `WeftBenchApp`, and local Maven publishing:
```yaml
- name: Run KMP JVM + Android Unit Tests & Build WeftBenchApp
  working-directory: android
  run: |
    ./gradlew :weft-core:jvmTest \
              :weft-core:testReleaseUnitTest \
              :weft-compose:jvmTest \
              :weft-compose:testReleaseUnitTest \
              :weft-core:compileKotlinWasmJs \
              :weft-compose:compileKotlinWasmJs \
              :WeftBenchApp:assembleRelease

- name: Smoke Test publishToMavenLocal & Verify Gradle Module Metadata
  working-directory: android
  run: |
    ./gradlew :weft-bom:publishToMavenLocal \
              :weft-core:publishToMavenLocal \
              :weft-compose:publishToMavenLocal
    python3 ../scripts/verify_maven_metadata.py --version "$(./gradlew -q printVersion)" --targets android,jvm,wasmJs
```

### 6.2 Atomic Multi-Target Release (`.github/workflows/release.yml` on `macos-14`)
Run on tag pushes (`v*`) on **`macos-14`** so Android NDK + JVM + WasmJS + iOS Arm64 + iOS Simulator Arm64 publish **atomically in a single Gradle invocation**, guaranteeing complete `.module` metadata:
```yaml
jobs:
  publish-kmp:
    runs-on: macos-14
    permissions:
      contents: read
      packages: write
    steps:
      - uses: actions/checkout@v4
      - uses: actions/setup-java@v4
        with: { distribution: temurin, java-version: 17 }
      - uses: android-actions/setup-android@v3
      - name: Install Android NDK & CMake
        run: sdkmanager "ndk;27.2.12479018" "cmake;3.22.1" "platforms;android-35"
      - name: Run Full 5-Target Test + Atomic Publish Smoke Check
        working-directory: android
        run: |
          ./gradlew :weft-core:jvmTest :weft-core:testReleaseUnitTest :weft-core:iosSimulatorArm64Test \
                    :weft-compose:jvmTest :weft-compose:testReleaseUnitTest \
                    :weft-bom:publishToMavenLocal :weft-core:publishToMavenLocal :weft-compose:publishToMavenLocal
          python3 ../scripts/verify_maven_metadata.py \
            --version "$(./gradlew -q printVersion)" \
            --targets android,jvm,iosArm64,iosSimulatorArm64,wasmJs
      - name: Publish All Targets to GitHub Packages
        working-directory: android
        env:
          GITHUB_ACTOR: ${{ github.actor }}
          GITHUB_TOKEN: ${{ secrets.GITHUB_TOKEN }}
        run: |
          ./gradlew :weft-bom:publishAllPublicationsToGitHubPackagesRepository \
                    :weft-core:publishAllPublicationsToGitHubPackagesRepository \
                    :weft-compose:publishAllPublicationsToGitHubPackagesRepository
```

### 6.3 Automated `.module` & `.pom` Verifier (`scripts/verify_maven_metadata.py`)
Validates inside `~/.m2/repository/dev/weft/` that:
1. `weft-bom-<ver>.pom` and `.module` exist and constrain `weft-core` and `weft-compose` at exact `<ver>`.
2. `weft-core-<ver>.module` and `weft-compose-<ver>.module` parse as valid JSON (`formatVersion: "1.1"`) and contain `available-at` links for **every required target** (`-android`, `-jvm`, `-iosarm64`, `-iossimulatorarm64`, `-wasm-js`).
3. Every linked target `.aar`/`.jar`/`.klib` + `.pom` + `.module` file exists and is non-empty, and `weft-core-android-<ver>.aar` contains `jni/arm64-v8a/libweft_jni.so`.

---

## 7. Architecture Decision Record (Ready to Drop in `docs/adr/`)

Save the following as **`docs/adr/ADR-005-kmp-commonmain-abi.md`** (renumber to next available ADR ID) in the same PR:

```markdown
# ADR-005: Lock `dev.weft:weft-*` KMP `commonMain` ABI, Target Matrix, and Zero-Alloc Buffer Views

- **Status:** Accepted
- **Date:** 2026-12-08
- **Supersedes:** Android-only Maven coordinates (`com.android.library` direct `release` publication)

## Context
Streamify and downstream Compose Multiplatform consumers place shared UI screens in `commonMain` across 5 targets (`android`, `jvm`, `iosArm64`, `iosSimulatorArm64`, `wasmJs`). Publishing Android-only AARs forces consumers to write boilerplate `expect`/`actual` shims around every Weft API.

## Decision
1. **Coordinates & Versioning:** Retain root Maven coordinates `dev.weft:weft-bom`, `dev.weft:weft-core`, and `dev.weft:weft-compose` starting at `0.3.0`, published as full Gradle Module Metadata KMP roots covering `android`, `jvm`, `iosArm64`, `iosSimulatorArm64`, and `wasmJs`.
2. **Zero-Alloc `commonMain` Buffer ABI:** Lock `expect class WeftFloatView`, `WeftIntView`, and `WeftByteView` to `java.nio.*Buffer`-compatible method signatures so Android and JVM compile via `actual typealias` with zero wrapper allocation.
3. **Target Backends:** Android remains C11/JNI + `@CriticalNative` + `Choreographer`; Desktop JVM ships pure-JVM 128-byte-padded `VarHandle` + `DirectByteBuffer` first; iOS uses Kotlin/Native atomics; WasmJS uses cooperative single-threaded rings; non-Android Compose targets share `skikoMain` (`withFrameNanos` + Skia `RuntimeEffect`).
4. **Atomic Publishing:** Release publications run on a single `macos-14` runner to guarantee complete 5-target `.module` metadata without cross-OS overwrite corruption.

## Consequences
- Zero regression to Android 22–87 ns kernel latency or 0 B/frame UI hot path.
- Existing Android-only Gradle consumers upgrade seamlessly via Gradle Module Metadata (`dev.weft:weft-core` $\rightarrow$ `-android.aar`).
- `WeftChannel` (`ViewModel`) is deprecated in `androidMain`; pure KMP `AutoCloseable` channels + `rememberWeft*Channel` become the canonical API.
```

---

## 8. Phased Rollout, Rollback & Documentation Gate (per `AGENTS.md`)

### Phased Execution
1. **Phase 1 (`weft-core` KMP + `weft-bom`):** Add `WeftFloatView`/`IntView`/`ByteView` (`actual typealias` on `jvmAndAndroidMain`), `JvmHazardFanout`, `iosMain`/`wasmJsMain` actuals, `weftNanoTime()`, move CMake paths, verify `WeftBenchApp` binary/latency parity on Vivo V2336.
2. **Phase 2 (`weft-compose` KMP):** Switch to JetBrains Compose Multiplatform `1.7.3`, extract `WeftFrameDriver` (`Choreographer` vs `withFrameNanos`), implement `skikoMain` `SkikoShaderBackend` + `WeftBitmapTexture`, move Workstreams 1–4 into `commonMain`, keep `Modifier.weftCanvas` in `androidMain`.
3. **Phase 3 (CI, Release & Streamify Verification):** Add `scripts/verify_maven_metadata.py`, update `_ci-android.yml` and `release.yml`, publish `0.3.0-alpha01` to GitHub Packages, and verify clean `commonMain` Gradle sync + builds across all 5 targets in Streamify (`composeApp`).
* **Rollback:** Publish under minor bump `0.3.0` while keeping `0.2.x` Android-only artifacts immutable on GitHub Packages.

### Documentation & Verification Checklist
* Update **`docs/systems/S02-weft-core.md`** (`WeftFloatView`/`IntView`/`ByteView`, `JvmHazardFanout`, `weftNanoTime`, `AutoCloseable` lifecycle).
* Update **`docs/systems/S03-jni-bridge.md`** (confirm Android C11 JNI & `@CriticalNative` unchanged under `androidMain`).
* Update **`docs/systems/S04-compose-heddle.md`** (`commonMain` vs `androidMain`/`skikoMain` split, `WeftFrameDriver`, Skiko `RuntimeEffect` & `Image` bridge).
* Update **`docs/systems/S05-build-ci-release.md`** (KMP Gradle setup, `macos-14` atomic release, `verify_maven_metadata.py`).
* Add **`docs/adr/ADR-005-kmp-commonmain-abi.md`**.
* Run documentation & metadata gates before merge:
  ```bash
  python3 scripts/verify_docs.py
  python3 scripts/verify_maven_metadata.py --version 0.3.0 --targets android,jvm,iosArm64,iosSimulatorArm64,wasmJs
  ```