package dev.weft.bench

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
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.weft.compose.ReattachPolicy
import dev.weft.compose.WeftHeddle
import dev.weft.compose.weftDraw
import dev.weft.compose.weftDrawWords
import kotlinx.coroutines.isActive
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

@Composable
fun WeftLayerPane(session: BenchSession, label: String, modifier: Modifier = Modifier) {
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

    val accent = Color(0xFF26C6DA)

    // Claim once per frame at the container's draw phase (zero recomposition, zero layout)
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
                accent = Color(0xFFAB47BC),
                readFloat = { idx -> java.lang.Float.intBitsToFloat(words[idx]) }
            )
            Trace.endSection()
        }
        PaneBadge(label, Color(0xFFAB47BC))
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
