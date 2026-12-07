package dev.weft.bench

import android.graphics.Bitmap
import android.graphics.Canvas as AndroidCanvas
import android.graphics.Paint
import android.os.Trace
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.weft.compose.ReattachPolicy
import dev.weft.compose.WeftHeddle
import dev.weft.compose.weftCanvas
import dev.weft.compose.weftDraw
import dev.weft.compose.weftDrawWords
import kotlinx.coroutines.isActive
import java.nio.FloatBuffer
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

@Composable
fun BenchRootScreen(session: BenchSession, modifier: Modifier = Modifier) {
    when (session.config.mode) {
        BenchMode.SPLIT -> {
            Row(modifier = modifier.fillMaxSize()) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .background(Color(0xFF141118))
                ) {
                    BaselineTreePane(session, label = "BASELINE TREE (Recomp+Layout)")
                }
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .background(Color(0xFF0E151B))
                ) {
                    WeftLayerPane(session, label = "WEFT LAYER (RenderNode)")
                }
            }
        }
        BenchMode.BASELINE -> BaselinePane(session, label = "BASELINE (StateFlow Canvas)", modifier = modifier)
        BenchMode.BASELINE_TREE -> BaselineTreePane(session, label = "BASELINE TREE (64 Bars + 32 Nodes)", modifier = modifier)
        BenchMode.WEFT_WORDS -> WeftWordsPane(session, label = "WEFT (weftDrawWords)", modifier = modifier)
        BenchMode.WEFT_LAYER -> WeftLayerPane(session, label = "WEFT LAYER (64 Bars + 32 Nodes)", modifier = modifier)
        BenchMode.WEFT_BUF -> WeftBufPane(session, label = "WEFT (weftDraw ByteBuffer)", modifier = modifier)
        BenchMode.WEFT_FANOUT -> WeftFanoutPane(session, label = "WEFT (Fanout Ring)", modifier = modifier)
    }
}

@Composable
fun BaselinePane(session: BenchSession, label: String, modifier: Modifier = Modifier) {
    val frame by session.baselineFlow.collectAsState()
    SideEffect {
        session.counters.baselineRecomps.incrementAndGet()
    }

    Box(modifier = modifier.fillMaxSize()) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            Trace.beginSection("Baseline::draw")
            session.counters.baselineDraws.incrementAndGet()
            drawBenchmarkScene(
                count = frame.size,
                accent = Color(0xFFFF7043),
                readFloat = { idx -> frame[idx] }
            )
            Trace.endSection()
        }
        PaneBadge(label, Color(0xFFFF7043))
    }
}

@Composable
fun BaselineTreePane(session: BenchSession, label: String, modifier: Modifier = Modifier) {
    val frame by session.baselineFlow.collectAsState()
    SideEffect {
        session.counters.baselineRecomps.incrementAndGet()
    }
    val accent = Color(0xFFFF7043)

    Column(modifier = modifier.fillMaxSize().padding(8.dp)) {
        val peak = if (frame.isNotEmpty()) (frame[0] * 100f).roundToInt() else 0
        PaneBadge("$label  peak=$peak", accent)

        // 32 moving particle Box nodes in composition/layout
        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            val nodes = 32
            for (i in 0 until nodes) {
                val v = if (frame.isNotEmpty()) frame[(64 + i) % frame.size].coerceIn(0f, 1f) else 0.5f
                val angle = (i.toFloat() / nodes) * 2f * PI.toFloat() + v * 1.5f
                val dx = (140f + cos(angle) * 110f * v).roundToInt()
                val dy = (140f + sin(angle) * 110f * v).roundToInt()
                Box(
                    modifier = Modifier
                        .offset { IntOffset(dx, dy) }
                        .size((6 + v * 6).dp)
                        .background(accent, CircleShape)
                )
            }
        }

        // 64 animated spectrum Box bars in composition/layout
        Row(
            modifier = Modifier.fillMaxWidth().height(160.dp),
            verticalAlignment = Alignment.Bottom,
            horizontalArrangement = Arrangement.spacedBy(1.dp)
        ) {
            for (i in 0 until 64) {
                val v = if (frame.isNotEmpty()) frame[i % frame.size].coerceIn(0.05f, 1f) else 0.1f
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height((v * 150f).dp)
                        .background(accent.copy(alpha = 0.8f))
                )
            }
        }
    }
}

private class BatchedWeftGeometry(accentColor: Color) {
    private val bars = 64
    private val dots = 32
    private val barVerts = FloatArray(bars * 4 * 2)
    private val barColors = IntArray(bars * 4)
    private val barIndices = ShortArray(bars * 6)
    private val dotVerts = FloatArray(dots * 4 * 2)
    private val dotTex = FloatArray(dots * 4 * 2)
    private val dotColors = IntArray(dots * 4)
    private val dotIndices = ShortArray(dots * 6)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val atlas: Bitmap = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        shader = android.graphics.BitmapShader(
            atlas,
            android.graphics.Shader.TileMode.CLAMP,
            android.graphics.Shader.TileMode.CLAMP
        )
    }

    init {
        val barArgb = accentColor.copy(alpha = 0.8f).toArgb()
        for (i in 0 until bars) {
            val vBase = i * 4
            val iBase = i * 6
            barIndices[iBase] = vBase.toShort()
            barIndices[iBase + 1] = (vBase + 1).toShort()
            barIndices[iBase + 2] = (vBase + 2).toShort()
            barIndices[iBase + 3] = vBase.toShort()
            barIndices[iBase + 4] = (vBase + 2).toShort()
            barIndices[iBase + 5] = (vBase + 3).toShort()
            barColors[vBase] = barArgb
            barColors[vBase + 1] = barArgb
            barColors[vBase + 2] = barArgb
            barColors[vBase + 3] = barArgb
        }

        val c = AndroidCanvas(atlas)
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = android.graphics.Color.WHITE }
        c.drawCircle(32f, 32f, 28f, p)

        val dotArgb = accentColor.toArgb()
        for (i in 0 until dots) {
            val vBase = i * 4
            val iBase = i * 6
            dotIndices[iBase] = vBase.toShort()
            dotIndices[iBase + 1] = (vBase + 1).toShort()
            dotIndices[iBase + 2] = (vBase + 2).toShort()
            dotIndices[iBase + 3] = vBase.toShort()
            dotIndices[iBase + 4] = (vBase + 2).toShort()
            dotIndices[iBase + 5] = (vBase + 3).toShort()
            dotColors[vBase] = dotArgb
            dotColors[vBase + 1] = dotArgb
            dotColors[vBase + 2] = dotArgb
            dotColors[vBase + 3] = dotArgb
            val tBase = i * 8
            dotTex[tBase] = 0f; dotTex[tBase + 1] = 0f
            dotTex[tBase + 2] = 64f; dotTex[tBase + 3] = 0f
            dotTex[tBase + 4] = 64f; dotTex[tBase + 5] = 64f
            dotTex[tBase + 6] = 0f; dotTex[tBase + 7] = 64f
        }
    }

    fun draw(canvas: AndroidCanvas, floats: FloatBuffer, width: Float, height: Float) {
        val cap = floats.capacity()
        if (cap <= 0 || width <= 0f || height <= 0f) return

        // 1. 64 spectrum bars in one drawVertices(TRIANGLES) call
        val barW = width / bars
        val maxBarH = height * 0.42f
        for (i in 0 until bars) {
            val v = floats.get(i % cap).coerceIn(0.05f, 1.0f)
            val bh = v * maxBarH
            val x0 = i * barW
            val x1 = x0 + (barW - 1f).coerceAtLeast(1f)
            val y0 = height - bh
            val y1 = height
            val idx = i * 8
            barVerts[idx] = x0; barVerts[idx + 1] = y0
            barVerts[idx + 2] = x1; barVerts[idx + 3] = y0
            barVerts[idx + 4] = x1; barVerts[idx + 5] = y1
            barVerts[idx + 6] = x0; barVerts[idx + 7] = y1
        }
        canvas.drawVertices(
            AndroidCanvas.VertexMode.TRIANGLES,
            barVerts.size,
            barVerts, 0,
            null, 0,
            barColors, 0,
            barIndices, 0,
            barIndices.size,
            paint
        )

        // 2. 32 orbital dots in one batched drawVertices(TRIANGLES) call using 64x64 SDF atlas
        val cx = width * 0.5f
        val cy = height * 0.34f
        val maxR = minOf(width, height) * 0.24f
        for (i in 0 until dots) {
            val v = floats.get((64 + i) % cap).coerceIn(0f, 1f)
            val angle = (i.toFloat() / dots) * 2f * PI.toFloat() + v * 1.5f
            val r = maxR * (0.35f + 0.65f * v)
            val px = cx + cos(angle) * r
            val py = cy + sin(angle) * r
            val half = (0.7f + v * 0.7f) * 7.0f
            val idx = i * 8
            dotVerts[idx] = px - half; dotVerts[idx + 1] = py - half
            dotVerts[idx + 2] = px + half; dotVerts[idx + 3] = py - half
            dotVerts[idx + 4] = px + half; dotVerts[idx + 5] = py + half
            dotVerts[idx + 6] = px - half; dotVerts[idx + 7] = py + half
        }
        canvas.drawVertices(
            AndroidCanvas.VertexMode.TRIANGLES,
            dotVerts.size,
            dotVerts, 0,
            dotTex, 0,
            dotColors, 0,
            dotIndices, 0,
            dotIndices.size,
            dotPaint
        )
    }
}

@Composable
fun WeftLayerPane(session: BenchSession, label: String, modifier: Modifier = Modifier) {
    val accent = Color(0xFF26C6DA)
    val channel = session.triadSlotChannel

    SideEffect {
        session.counters.weftRecomps.incrementAndGet()
    }

    if (channel != null) {
        val geom = remember(accent) { BatchedWeftGeometry(accent) }
        Box(
            modifier = modifier
                .fillMaxSize()
                .padding(8.dp)
                .weftCanvas(channel, session.freshnessRing) { canvas, floats, _, w, h ->
                    Trace.beginSection("WeftLayer::drawVerticesAtlas")
                    session.counters.weftDraws.incrementAndGet()
                    geom.draw(canvas, floats, w, h)
                    Trace.endSection()
                }
        ) {
            PaneBadge(label, accent)
        }
        return
    }

    val heddle = remember(session) {
        WeftHeddle(session.steward, session.weft, ReattachPolicy.PRESERVE_HELD)
    }
    val dst = remember(session.config.payloadFloats) {
        IntArray(session.config.payloadFloats)
    }
    var vsyncTick by remember { mutableLongStateOf(0L) }

    LaunchedEffect(session) {
        while (isActive) {
            withFrameNanos { nanos -> vsyncTick = nanos }
        }
    }

    // Fallback when native libweft_core.so is unavailable
    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(8.dp)
            .weftDrawWords(heddle, dst) { _, _ ->
                val _t = vsyncTick
                if (_t != Long.MIN_VALUE) {
                    session.counters.weftDraws.incrementAndGet()
                }
            }
    ) {
        PaneBadge(label, accent)

        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            val nodes = 32
            for (i in 0 until nodes) {
                Box(
                    modifier = Modifier
                        .size(9.dp)
                        .graphicsLayer {
                            val _t = vsyncTick
                            if (_t == Long.MIN_VALUE || dst.isEmpty()) return@graphicsLayer
                            val v = java.lang.Float.intBitsToFloat(dst[(64 + i) % dst.size]).coerceIn(0f, 1f)
                            val angle = (i.toFloat() / nodes) * 2f * PI.toFloat() + v * 1.5f
                            translationX = (140f + cos(angle) * 110f * v) * density
                            translationY = (140f + sin(angle) * 110f * v) * density
                            scaleX = 0.7f + v * 0.7f
                            scaleY = 0.7f + v * 0.7f
                        }
                        .background(accent, CircleShape)
                )
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth().height(160.dp),
            verticalAlignment = Alignment.Bottom,
            horizontalArrangement = Arrangement.spacedBy(1.dp)
        ) {
            for (i in 0 until 64) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height(150.dp)
                        .graphicsLayer {
                            val _t = vsyncTick
                            if (_t == Long.MIN_VALUE || dst.isEmpty()) return@graphicsLayer
                            val v = java.lang.Float.intBitsToFloat(dst[i % dst.size]).coerceIn(0.05f, 1f)
                            transformOrigin = TransformOrigin(0.5f, 1f)
                            scaleY = v
                        }
                        .background(accent.copy(alpha = 0.8f))
                )
            }
        }
    }
}

@Composable
fun WeftWordsPane(session: BenchSession, label: String, modifier: Modifier = Modifier) {
    val heddle = remember(session) {
        WeftHeddle(session.steward, session.weft, ReattachPolicy.PRESERVE_HELD)
    }
    val dst = remember(session.config.payloadFloats) {
        IntArray(session.config.payloadFloats)
    }
    var vsyncTick by remember { mutableLongStateOf(0L) }

    LaunchedEffect(session) {
        while (isActive) {
            withFrameNanos { nanos -> vsyncTick = nanos }
        }
    }

    SideEffect {
        session.counters.weftRecomps.incrementAndGet()
    }

    Box(modifier = modifier.fillMaxSize()) {
        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .weftDrawWords(heddle, dst) { words, count ->
                    Trace.beginSection("WeftWords::draw")
                    val _t = vsyncTick
                    if (_t == Long.MIN_VALUE) return@weftDrawWords
                    session.counters.weftDraws.incrementAndGet()
                    drawBenchmarkScene(
                        count = count,
                        accent = Color(0xFF26C6DA),
                        readFloat = { idx -> java.lang.Float.intBitsToFloat(words[idx]) }
                    )
                    Trace.endSection()
                }
        ) {}
        PaneBadge(label, Color(0xFF26C6DA))
    }
}

@Composable
fun WeftBufPane(session: BenchSession, label: String, modifier: Modifier = Modifier) {
    val heddle = remember(session) {
        WeftHeddle(session.steward, session.weft, ReattachPolicy.PRESERVE_HELD)
    }
    var vsyncTick by remember { mutableLongStateOf(0L) }

    LaunchedEffect(session) {
        while (isActive) {
            withFrameNanos { nanos -> vsyncTick = nanos }
        }
    }

    SideEffect {
        session.counters.weftRecomps.incrementAndGet()
    }

    Box(modifier = modifier.fillMaxSize()) {
        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .weftDraw(heddle) { buf ->
                    Trace.beginSection("WeftBuf::draw")
                    val _t = vsyncTick
                    if (_t == Long.MIN_VALUE) return@weftDraw
                    session.counters.weftDraws.incrementAndGet()
                    val count = session.config.payloadFloats
                    drawBenchmarkScene(
                        count = count,
                        accent = Color(0xFF66BB6A),
                        readFloat = { idx -> buf.getFloat(idx * 4) }
                    )
                    Trace.endSection()
                }
        ) {}
        PaneBadge(label, Color(0xFF66BB6A))
    }
}

@Composable
fun WeftFanoutPane(session: BenchSession, label: String, modifier: Modifier = Modifier) {
    val accent = Color(0xFFAB47BC)
    val hpReader = session.hpUiReader

    SideEffect {
        session.counters.weftRecomps.incrementAndGet()
    }

    if (hpReader != null) {
        val geom = remember(accent) { BatchedWeftGeometry(accent) }
        Box(
            modifier = modifier
                .fillMaxSize()
                .padding(8.dp)
                .weftCanvas(hpReader, session.freshnessRing) { canvas, floats, _, w, h ->
                    Trace.beginSection("WeftFanout::hpDraw")
                    session.counters.weftDraws.incrementAndGet()
                    geom.draw(canvas, floats, w, h)
                    Trace.endSection()
                }
        ) {
            PaneBadge(label, accent)
        }
        return
    }

    var vsyncTick by remember { mutableLongStateOf(0L) }

    LaunchedEffect(session) {
        while (isActive) {
            withFrameNanos { nanos -> vsyncTick = nanos }
        }
    }

    Box(modifier = modifier.fillMaxSize()) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            Trace.beginSection("WeftFanout::draw")
            val _t = vsyncTick
            if (_t == Long.MIN_VALUE) return@Canvas
            val claim = session.fanoutUiReader.claim()
            val words = session.fanoutUiReader.view()
            session.counters.weftDraws.incrementAndGet()
            session.counters.fanoutDrops.addAndGet(claim.dropped)
            drawBenchmarkScene(
                count = words.size,
                accent = accent,
                readFloat = { idx -> java.lang.Float.intBitsToFloat(words[idx]) }
            )
            Trace.endSection()
        }
        PaneBadge(label, accent)
    }
}

private inline fun DrawScope.drawBenchmarkScene(
    count: Int,
    accent: Color,
    readFloat: (Int) -> Float
) {
    if (count <= 0) return
    val w = size.width
    val h = size.height

    // 1. Spectrum bars across bottom half (scales up to 512 bars)
    val bars = count.coerceAtMost(512)
    val barW = w / bars
    for (i in 0 until bars) {
        val v = readFloat(i).coerceIn(0.05f, 1.0f)
        val bh = v * h * 0.42f
        drawRect(
            color = accent.copy(alpha = 0.72f),
            topLeft = Offset(i * barW, h - bh),
            size = Size((barW - 0.5f).coerceAtLeast(1f), bh)
        )
    }

    // 2. Orbital particles in upper half (scales up to 256 particles)
    val cx = w * 0.5f
    val cy = h * 0.34f
    val maxR = minOf(w, h) * 0.24f
    val nodes = (count - bars).coerceIn(16, 256)
    for (i in 0 until nodes) {
        val v = readFloat((bars + i) % count).coerceIn(0f, 1f)
        val angle = (i.toFloat() / nodes) * 2f * PI.toFloat() + v * 1.5f
        val r = maxR * (0.35f + 0.65f * v)
        val px = cx + cos(angle) * r
        val py = cy + sin(angle) * r
        drawCircle(
            color = accent,
            radius = 3f + v * 3.5f,
            center = Offset(px, py)
        )
    }

    drawCircle(
        color = accent.copy(alpha = 0.25f),
        radius = maxR,
        center = Offset(cx, cy),
        style = Stroke(width = 2f)
    )
}

@Composable
private fun PaneBadge(text: String, accent: Color) {
    Column(modifier = Modifier.padding(8.dp)) {
        Text(
            text = text,
            color = accent,
            fontSize = 12.sp
        )
    }
}
