package dev.weft.compose.shader

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import dev.weft.WeftConfig
import dev.weft.boot.WeftBootGate
import dev.weft.telemetry.WeftTelemetry

/**
 * Idempotent shader compilation / pipeline warmup across Android (AGSL) and Skiko (SkSL).
 * Call post-first-frame so driver shader compilation never stalls mid-scroll.
 */
public object WeftShaderWarmup {
    private val warmedKeys = mutableSetOf<String>()

    /**
     * Compiles [agslSource] / [skslSource] once per [key]. Safe to invoke repeatedly.
     * Returns `true` if a new compilation occurred, `false` if already warmed.
     */
    public fun warmSpec(
        key: String,
        agslSource: String,
        skslSource: String = agslSource,
    ): Boolean {
        if (!warmedKeys.add(key)) return false
        WeftShaderBackendFactory.create(agslSource = agslSource, skslSource = skslSource)
        WeftTelemetry.recordShaderWarmup()
        return true
    }

    public fun isWarmed(key: String): Boolean = warmedKeys.contains(key)
}

/**
 * Schedules one-shot shader pre-compilation after composition commits.
 */
@Composable
public fun WeftShaderWarmupEffect(
    specs: List<Triple<String, String, String>>,
) {
    var warmed by remember { mutableStateOf(!WeftConfig.deferBootInit || WeftBootGate.isWarmed) }
    DisposableEffect(Unit) {
        if (!warmed) {
            WeftBootGate.onWarmed { warmed = true }
        }
        onDispose { }
    }
    LaunchedEffect(specs, warmed) {
        if (!warmed) return@LaunchedEffect
        for (i in specs.indices) {
            val (key, agsl, sksl) = specs[i]
            WeftShaderWarmup.warmSpec(key = key, agslSource = agsl, skslSource = sksl)
        }
    }
}
