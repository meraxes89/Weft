package dev.weft.bench

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Bundle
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

    DisposableEffect(session) {
        session.start()
        onDispose { session.stop() }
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
