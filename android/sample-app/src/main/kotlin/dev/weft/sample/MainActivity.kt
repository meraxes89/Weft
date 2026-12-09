package dev.weft.sample

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.weft.Steward
import dev.weft.boot.WeftBootGate
import dev.weft.compose.ReattachPolicy
import dev.weft.compose.WeftHeddle
import dev.weft.compose.rememberWeftHeddle
import dev.weft.compose.weftDraw
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    WeftSampleScreen()
                }
            }
        }
    }
}

private enum class VisualMode(val label: String) {
    ORBIT("Orbit"),
    PULSE("Pulse"),
    WAVE("Wave")
}

@Composable
fun WeftSampleScreen() {
    // ADR-0005 boot gate: advance Frame0 -> PostFrame1 after the first frame
    // is drawn, which fires TriadNative's deferred System.loadLibrary. This
    // must happen BEFORE the Steward is constructed, because Steward resolves
    // its native handle once at construction; a pre-gate Steward would pin
    // the JVM fallback for the life of the screen.
    var booted by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        withFrameNanos { }
        WeftBootGate.markFirstFrameDrawn()
        booted = true
    }
    if (!booted) return

    val steward: Steward = viewModel()
    val heddle: WeftHeddle = rememberWeftHeddle(
        capacity = 512,
        policy = ReattachPolicy.REVOKE_AND_RENEW,
        steward = steward
    )

    var mode by remember { mutableStateOf(VisualMode.ORBIT) }
    var pubCount by remember { mutableLongStateOf(0L) }
    var claimCount by remember { mutableLongStateOf(0L) }
    var lastSeq by remember { mutableLongStateOf(0L) }
    val drawTick = remember { mutableLongStateOf(0L) }

    val isNative = remember(heddle) { heddle.weft.isNativeBacked }

    // Vsync-paced producer writing binary payload into the Triad channel:
    //   [0..3]   int: seq
    //   [4..7]   float: phaseRad (0..2pi)
    //   [8..11]  float: hueNorm (0..1)
    //   [12..15] float: pulseNorm (0..1)
    LaunchedEffect(heddle) {
        var seq = 0
        var phase = 0f
        while (isActive) {
            seq++
            phase = (phase + 0.045f) % (2f * PI.toFloat())
            val hueNorm = ((seq % 360) / 360f)
            val pulseNorm = 0.5f + 0.5f * sin(phase * 2f)

            val buf = heddle.weft.wBegin()
            buf.putInt(0, seq)
            buf.putFloat(4, phase)
            buf.putFloat(8, hueNorm)
            buf.putFloat(12, pulseNorm)
            heddle.weft.publish(seq = seq, payloadLen = 16)
            drawTick.longValue = seq.toLong()
            withFrameNanos { it }
        }
    }

    // Slow telemetry sampler (decoupled from 60/120Hz draw phase).
    LaunchedEffect(heddle) {
        while (isActive) {
            pubCount = heddle.weft.tPublishCount()
            claimCount = heddle.weft.tClaimCount()
            lastSeq = heddle.weft.rSeq().toLong()
            delay(250)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF0D1117))
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = if (isNative) "Weft Backend: C11 Native (libweft_core.so)" else "Weft Backend: JVM Fallback",
                color = if (isNative) Color(0xFF58A6FF) else Color(0xFFF0883E),
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.testTag("backend_label")
            )
            Text(
                text = "pub=$pubCount  claim=$claimCount  seq=$lastSeq",
                color = Color(0xFFC9D1D9),
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.testTag("telemetry_label")
            )
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                VisualMode.entries.forEach { entry ->
                    FilterChip(
                        selected = mode == entry,
                        onClick = { mode = entry },
                        label = { Text(entry.label) },
                        modifier = Modifier.testTag("mode_${entry.name.lowercase()}")
                    )
                }
            }
        }

        Box(modifier = Modifier.fillMaxSize()) {
            Canvas(
                modifier = Modifier
                    .fillMaxSize()
                    .testTag("weft_canvas")
                    .weftDraw(heddle) { buf ->
                        // Deferred state read: invalidates draw phase only (zero recomposition/layout).
                        drawTick.longValue
                        // Draw-phase read only: zero recomposition, zero allocation.
                        val phase = buf.getFloat(4)
                        val hueNorm = buf.getFloat(8).coerceIn(0f, 1f)
                        val pulseNorm = buf.getFloat(12).coerceIn(0f, 1f)

                        val cx = size.width * 0.5f
                        val cy = size.height * 0.5f
                        val baseR = size.minDimension * 0.28f
                        val accent = Color.hsv(hueNorm * 360f, 0.72f, 0.95f)

                        when (mode) {
                            VisualMode.ORBIT -> {
                                drawCircle(
                                    color = accent.copy(alpha = 0.22f),
                                    radius = baseR * (0.85f + 0.2f * pulseNorm),
                                    center = Offset(cx, cy),
                                    style = Stroke(width = 4f)
                                )
                                val count = 8
                                for (i in 0 until count) {
                                    val a = phase + i * (2f * PI.toFloat() / count)
                                    val px = cx + cos(a) * baseR
                                    val py = cy + sin(a) * baseR
                                    drawCircle(
                                        color = accent,
                                        radius = 12f + 10f * pulseNorm,
                                        center = Offset(px, py)
                                    )
                                }
                            }
                            VisualMode.PULSE -> {
                                for (ring in 1..4) {
                                    val frac = ((pulseNorm + ring * 0.25f) % 1f)
                                    drawCircle(
                                        color = accent.copy(alpha = (1f - frac) * 0.8f),
                                        radius = baseR * (0.25f + frac * 1.1f),
                                        center = Offset(cx, cy),
                                        style = Stroke(width = 5f)
                                    )
                                }
                            }
                            VisualMode.WAVE -> {
                                val bars = 24
                                val stepX = size.width / (bars + 1)
                                for (i in 1..bars) {
                                    val h = sin(phase + i * 0.35f) * (size.height * 0.22f)
                                    val x = stepX * i
                                    drawLine(
                                        color = accent,
                                        start = Offset(x, cy - h),
                                        end = Offset(x, cy + h),
                                        strokeWidth = 8f
                                    )
                                }
                            }
                        }
                    }
            ) {}
        }
    }
}
