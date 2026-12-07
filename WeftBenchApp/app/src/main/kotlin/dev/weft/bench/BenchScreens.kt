package dev.weft.bench

import android.os.Trace
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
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
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.weft.compose.ReattachPolicy
import dev.weft.compose.WeftHeddle
import dev.weft.compose.weftDraw
import dev.weft.compose.weftDrawWords
import kotlinx.coroutines.isActive
import kotlin.math.PI
import kotlin.math.cos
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
                    BaselinePane(session, label = "BASELINE (StateFlow)")
                }
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .background(Color(0xFF0E151B))
                ) {
                    WeftWordsPane(session, label = "WEFT (weftDrawWords)")
                }
            }
        }
        BenchMode.BASELINE -> BaselinePane(session, label = "BASELINE (StateFlow)", modifier = modifier)
        BenchMode.WEFT_WORDS -> WeftWordsPane(session, label = "WEFT (weftDrawWords)", modifier = modifier)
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
            val n = frame.size
            drawBenchmarkScene(
                count = n,
                accent = Color(0xFFFF7043),
                readFloat = { idx -> frame[idx] }
            )
            Trace.endSection()
        }
        PaneBadge(label, Color(0xFFFF7043))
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
        // Read vsyncTick inside DrawScope only (graphicsLayer/drawWithContent) so
        // the composable itself never recomposes.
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

    // 1. Spectrum bars across bottom half
    val bars = count.coerceAtMost(64)
    val barW = w / bars
    for (i in 0 until bars) {
        val v = readFloat(i).coerceIn(0.05f, 1.0f)
        val bh = v * h * 0.42f
        drawRect(
            color = accent.copy(alpha = 0.72f),
            topLeft = Offset(i * barW + 1f, h - bh),
            size = Size((barW - 2f).coerceAtLeast(1f), bh)
        )
    }

    // 2. Orbital particles in upper half driven by remaining floats
    val cx = w * 0.5f
    val cy = h * 0.34f
    val maxR = minOf(w, h) * 0.24f
    val nodes = (count - bars).coerceIn(8, 96)
    for (i in 0 until nodes) {
        val v = readFloat((bars + i) % count).coerceIn(0f, 1f)
        val angle = (i.toFloat() / nodes) * 2f * PI.toFloat() + v * 1.5f
        val r = maxR * (0.35f + 0.65f * v)
        val px = cx + cos(angle) * r
        val py = cy + sin(angle) * r
        drawCircle(
            color = accent,
            radius = 3.5f + v * 4f,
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
