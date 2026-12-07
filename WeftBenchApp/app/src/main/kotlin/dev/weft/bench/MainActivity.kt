package dev.weft.bench

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Bundle
import android.os.Debug
import android.os.Handler
import android.os.HandlerThread
import android.os.PerformanceHintManager
import android.os.Process
import android.view.FrameMetrics
import android.view.Window
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.weft.Steward
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

class MainActivity : ComponentActivity() {

    private var configState = mutableStateOf(BenchConfig())

    private val configReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            configState.value = BenchConfig.fromIntent(intent)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        configState.value = BenchConfig.fromIntent(intent)

        if (intent?.getBooleanExtra("alloc_audit", false) == true &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
        ) {
            try {
                Debug.attachJvmtiAgent("libweft_alloc_audit.so", null, classLoader)
            } catch (_: Throwable) {
                // Only supported on debuggable/profileable builds
            }
        }

        val filter = IntentFilter(ACTION_CONFIG)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(configReceiver, filter, RECEIVER_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(configReceiver, filter)
        }

        setContent {
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize(), color = Color(0xFF0B0E14)) {
                    val cfg by configState
                    WeftBenchAppScreen(
                        config = cfg,
                        onSelectMode = { mode -> configState.value = cfg.copy(mode = mode) }
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        configState.value = BenchConfig.fromIntent(intent)
    }

    override fun onDestroy() {
        unregisterReceiver(configReceiver)
        super.onDestroy()
    }

    companion object {
        const val ACTION_CONFIG = "dev.weft.bench.CONFIG"
    }
}

@Composable
fun WeftBenchAppScreen(
    config: BenchConfig,
    onSelectMode: (BenchMode) -> Unit
) {
    val steward: Steward = viewModel()
    val session = remember(config, steward) { BenchSession(config, steward) }
    val context = LocalContext.current
    session.resultFile = remember(context) {
        context.getExternalFilesDir(null)?.let { java.io.File(it, "last_result.json") }
    }

    DisposableEffect(session) {
        val activity = context as? ComponentActivity
        if (activity != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val display = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                activity.display
            } else {
                @Suppress("DEPRECATION")
                activity.windowManager.defaultDisplay
            }
            if (display != null) {
                val maxMode = display.supportedModes.maxByOrNull { it.refreshRate }
                if (maxMode != null) {
                    val lp = activity.window.attributes
                    if (lp.preferredDisplayModeId != maxMode.modeId) {
                        lp.preferredDisplayModeId = maxMode.modeId
                        activity.window.attributes = lp
                    }
                }
                val activeMode = display.mode
                session.activeDisplayModeId = activeMode.modeId
                session.activeDisplayHz = activeMode.refreshRate
            }
        }
        val fmThread = HandlerThread("weft-frame-metrics").apply { start() }
        val fmHandler = Handler(fmThread.looper)
        val fmListener = Window.OnFrameMetricsAvailableListener { _, frameMetrics, _ ->
            val vsyncTs = frameMetrics.getMetric(FrameMetrics.VSYNC_TIMESTAMP)
            val totalDur = frameMetrics.getMetric(FrameMetrics.TOTAL_DURATION)
            val animDur = frameMetrics.getMetric(FrameMetrics.ANIMATION_DURATION)
            val drawDur = frameMetrics.getMetric(FrameMetrics.DRAW_DURATION)
            val syncDur = frameMetrics.getMetric(FrameMetrics.SYNC_DURATION)
            val cmdDur = frameMetrics.getMetric(FrameMetrics.COMMAND_ISSUE_DURATION)
            session.onFrameMetrics(vsyncTs, totalDur, animDur, drawDur, syncDur, cmdDur)
        }
        activity?.window?.addOnFrameMetricsAvailableListener(fmListener, fmHandler)

        val adpfSession: PerformanceHintManager.Session? =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val phm = context.getSystemService(PerformanceHintManager::class.java)
                phm?.createHintSession(intArrayOf(Process.myTid()), 8_333_333L)
            } else null

        session.start()
        onDispose {
            session.stop()
            activity?.window?.removeOnFrameMetricsAvailableListener(fmListener)
            fmThread.quitSafely()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                adpfSession?.close()
            }
        }
    }

    var hudText by remember { mutableStateOf("initializing...") }
    LaunchedEffect(session) {
        while (isActive) {
            session.snapshotRuntimeStats()
            val c = session.counters
            val allocMb = (c.bytesAllocated.get() / (1024.0 * 1024.0))
            val allocStr = String.format(java.util.Locale.US, "%.2f", allocMb)
            hudText = buildString {
                append("mode=${config.mode.cliName} hz=${config.hz} floats=${config.payloadFloats} ")
                append("native=${session.weft.isNativeBacked} pub=${c.publishes.get()} ")
                append("baseRecomp=${c.baselineRecomps.get()} baseDraw=${c.baselineDraws.get()} ")
                append("weftRecomp=${c.weftRecomps.get()} weftDraw=${c.weftDraws.get()} ")
                append("gc=${c.gcCount.get()} blkGc=${c.blockingGc.get()} allocMB=$allocStr done=${c.done.get()}")
            }
            delay(500)
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color(0xFF121722))
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 8.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            BenchMode.entries.forEach { m ->
                FilterChip(
                    selected = config.mode == m,
                    onClick = { onSelectMode(m) },
                    label = { Text(m.cliName, fontSize = 11.sp) }
                )
            }
        }

        Text(
            text = hudText,
            color = Color(0xFFB0BEC5),
            fontSize = 11.sp,
            modifier = Modifier
                .fillMaxWidth()
                .background(Color(0xFF0E131C))
                .padding(horizontal = 8.dp, vertical = 4.dp)
        )

        BenchRootScreen(
            session = session,
            modifier = Modifier.weight(1f)
        )
    }
}
